#version 150
in vec3 normal;
in vec3 viewPos;
out vec4 result;
void main(){
    result=vec4(normalize(normal),-viewPos.z);
}
