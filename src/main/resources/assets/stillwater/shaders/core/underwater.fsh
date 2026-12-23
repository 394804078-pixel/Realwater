#version 150
#moj_import <stillwater:optics.glsl>

uniform sampler2D SceneColor;
uniform sampler2D SceneDepth;
uniform mat4 ClipToWorld;
uniform vec3 Eye;
uniform vec2 Daylight;

in vec2 uv;
out vec4 fragColor;

void main() {
    float depth = texture(SceneDepth, uv).r;
    vec4 world = ClipToWorld * vec4(vec3(uv, depth) * 2.0 - 1.0, 1.0);
    vec3 p = world.xyz / world.w;
    float path = length(p);
    vec2 bed = p.xz + Eye.xy - vec2(Daylight.x, 0.0) * p.y * .67;
    float footprint = max(length(dFdx(p)), length(dFdy(p)));
    float focus = caustics(bed, Eye.z, footprint);
    vec3 scene = texture(SceneColor, uv).rgb;
    vec3 color = underwaterColor(scene * scene * (1.0 + 1.25 * focus * Daylight.y), path, Daylight.y);
    fragColor = vec4(sqrt(max(vec3(0.), color)), 1.0);
}
