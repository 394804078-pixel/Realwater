#version 150
in vec3 viewPos;
uniform mat4 Proj;
uniform sampler2D OpaqueDepth;
uniform vec2 Pixel;
out vec2 result;
void main(){
    // Integrate signed depths. Each matched entrance and exit contributes
    // its actual thickness, even with multiple layers of falling water.
    float d=textureLod(OpaqueDepth,gl_FragCoord.xy*Pixel,0.).r;
    float z=Proj[3][2]/(2.*d-1.+Proj[2][2]);
    result=vec2((gl_FrontFacing ? -1. : 1.)*min(-viewPos.z,z),
                gl_FrontFacing && -viewPos.z<z ? 1. : 0.);
}
