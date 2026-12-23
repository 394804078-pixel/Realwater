#version 430 core
layout(local_size_x=128) in;

// Positions are in blocks. Grid faces store weighted sums of momentum in
// fixed point for deterministic atomics on hardware without atomic floats.
// last.xyz stores a transport velocity correction. The fourth components
// carry the spray timer (sorting rank during binning), air and pressure.
struct Drop { vec4 last; vec4 pos; vec4 velocity; };
struct Node { int key; int mass; ivec2 x; ivec2 y; ivec2 z; };
struct Faces { vec4 velocity; vec4 original; };
struct Equation { int l; int r; int b; int t; int n; int f; float rhs; float inv; };

#ifdef HISTORY
layout(std430, binding=0) buffer History { uint history[]; };
#else
layout(std430, binding=0) buffer Source { Drop src[]; };
#endif
layout(std430, binding=1) buffer Destination { Drop dst[]; };
// First 16 bytes double as a DrawArraysIndirectCommand. Triples starting
// at offsets 12, 15, 18 and 21 are DispatchIndirectCommands.
// The surface has a separate indirect draw at byte 96, then a vertex
// counter, overflow marker and dispatch triple at word 30.
layout(std430, binding=2) buffer State { uint counter[33]; };
layout(std430, binding=3) buffer IndexMap { int addresses[]; };
layout(std430, binding=4) buffer GridNodes { Node nodes[]; };
layout(std430, binding=5) buffer VelocityGrid { Faces faces[]; };
#ifdef MESH
layout(std430, binding=6) buffer Topology { uvec4 quads[]; };
#else
layout(std430, binding=6) buffer Equations { Equation eq[]; };
#endif
layout(std430, binding=7) buffer Pressure { float p[]; };
// Half-block spatial bins. Sorting keeps the MAC stencil of each warp in
// cache even after prolonged turbulent mixing.
const int TILES=64*48*64;
// One layer per possible block top, at four samples per block in XZ.
const int BED=128*128*24;
layout(std430, binding=8) buffer Terrain {
    uint masks[24576]; uint tileCount[TILES]; uint tileOffset[TILES];
    uint groundMass[BED]; float film[BED];
    uint impactLoad[BED]; vec2 wave[2*BED];
};
uniform int waveOffset;
int bedKey(ivec2 xz,int y){return xz.x+128*(xz.y+128*y);}
int tileOf(vec3 x) {
    ivec3 b=ivec3(x*2.);
    return b.x+64*(b.z+64*b.y);
}

uniform int res;
uniform ivec3 dims;
uniform int capacity;
uniform float dt;
uniform float flipRatio;

const float fixedScale=2048.;
// Inverse distance in cells to the atmospheric-pressure boundary. The
// particle splat estimates the wet fraction. A full surface cell has its
// boundary half a cell from the centre. Limit tiny cut cells for stability.
float freeWeight(int id) {
    return 1./clamp(float(nodes[id].mass)/(16.*fixedScale),.33,.85);
}
const float g=24.;
const int W=32, H=24, L=32;
const vec3 BOX=vec3(W,H,L);

bool outside(vec3 x) {
    return any(lessThan(x,vec3(0))) || any(greaterThanEqual(x,BOX));
}
bool solidVoxel(ivec3 q) {
    if (any(lessThan(q,ivec3(0))) || any(greaterThanEqual(q,ivec3(W,H,L)*3))) return false;
    ivec3 b=q/3, v=q-3*b;
    uint mask=masks[b.x+W*(b.y+H*b.z)];
    return (mask & (1u << (v.x+3*v.y+9*v.z))) != 0u;
}
bool solidPoint(vec3 x) { return solidVoxel(ivec3(floor(3.*x))); }
bool solidGrid(ivec3 q) {
    if(any(lessThan(q,ivec3(2)))) return false;
    return solidVoxel(((q-ivec3(2))*6+ivec3(3))/(2*res));
}
int key(ivec3 q) { return q.x + dims.x*(q.y + dims.y*q.z); }
ivec3 coordinates(int k) {
    int d=k/dims.x;
    return ivec3(k-d*dims.x,d%dims.y,d/dims.y);
}
float rng(uint seed) {
    seed^=seed>>16;
    seed*=0x7feb352du;
    seed^=seed>>15;
    seed*=0x846ca68bu;
    seed^=seed>>16;
    return float(seed>>8u)*(1./16777216.)-.5;
}
int gridKey(vec3 x) { return key(ivec3(x*res)+2); }
void initializeNode(int id,int k) {
    nodes[id]=Node(k,0,ivec2(0),ivec2(0),ivec2(0));
    atomicExchange(addresses[k],id);
}
// The narrow band of falling cells needs one extra ring of dual cells.
// Restrict this to moving water clear of the floor and domain padding.
float fallWeight(ivec3 q,vec3 v) {
    float descent=smoothstep(.72,3.4,-v.y);
    if(descent<=0. || any(lessThan(q,ivec3(3))) || any(greaterThanEqual(q,dims-3))) return 0.;
    vec3 x=(vec3(q)-1.5)/float(res);
    if(solidPoint(x-vec3(0.,.97/float(res),0.))) return 0.;
    return descent;
}
