#version 150
uniform samplerBuffer Vertices;
uniform usamplerBuffer Quads;
uniform vec3 Origin;
uniform mat4 Proj;
uniform mat4 View;
uniform float Delay;

out vec3 viewPos;
out vec3 normal;
out float spray;
const int indexLut[6]=int[6](0,1,2,0,2,3);

void main(){
    uvec4 face=texelFetch(Quads,gl_VertexID/6);
    int slot=int(face[indexLut[gl_VertexID%6]])*2;
    vec4 point=texelFetch(Vertices,slot);
    vec4 direction=texelFetch(Vertices,slot+1);
    // Only the normal component moves the interface. Do not slide vertices
    // down a stationary jet or make the top of a resting pool vibrate.
    float motion=clamp(direction.w,-16.,16.)*smoothstep(.10,.75,abs(direction.w));
    vec3 world=point.xyz+Origin-direction.xyz*motion*Delay;
    viewPos=(View*vec4(world,1.)).xyz;
    normal=mat3(View)*direction.xyz;
    spray=point.w;
    gl_Position=Proj*vec4(viewPos,1.);
}
