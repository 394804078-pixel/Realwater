#version 150

#moj_import <light.glsl>
#moj_import <fog.glsl>

in vec3 Position;
in vec4 Color;
in vec2 UV0;
in ivec2 UV2;
in vec3 Normal;

uniform sampler2D Sampler2;
uniform mat4 ModelViewMat;
uniform mat4 ProjMat;
uniform vec3 ChunkOffset;
uniform int FogShape;
uniform vec4 Waves;
uniform vec3 Weather;
uniform sampler2D RippleField;
uniform vec4 WindowData;
uniform float CameraY;

out vec3 relativePos;
out vec3 basePos;
out vec4 shadedColor;
out vec2 texCoord;
out vec3 illumination;
out float skyLight;
out float vertexDistance;
flat out int water;
flat out vec2 flow;
out vec2 fallData;
flat out int falling;

// Keep the geometric swell continuous across chunks, including the top of waterfall sides.
float swell(vec2 p, float time) {
    const float k = 6.28318530718 / 256.0;
    return 0.021 * sin(k * (dot(p, vec2(24.0, 13.0)) - 90.0 * time))
         + 0.013 * sin(k * (dot(p, vec2(-17.0, 39.0)) - 121.0 * time))
         + 0.007 * sin(k * (dot(p, vec2(63.0, -7.0)) - 148.0 * time));
}

void main() {
    basePos = Position + ChunkOffset;
    relativePos = basePos;
    falling = int(Normal.x < -.99 && Normal.y < -.55);
    water = int(falling == 1 || (Normal.x > 0.99 && Normal.y > 0.49 && Normal.z < -0.49));
    flow = falling == 1 ? vec2(0.) : (Normal.yz * 127.0 - vec2(95.0, -95.0)) / 31.0;
    fallData = vec2((round(Normal.z * 127.0) + 127.0) * .25, (Normal.y + 1.0) * 2.5);
    if (water == 1) {
        float height = fract(Position.y);
        float edge = smoothstep(0.06, 0.72, height) * (1.0 - smoothstep(0.91, 0.999, height));
        float lift = min(1.9, Waves.w + Weather.x * 0.4) * swell(basePos.xz + Waves.xy, Waves.z);
        vec2 q = (basePos.xz + WindowData.xy) / max(WindowData.z, 1.0);
        if (WindowData.z > 0.0 && all(greaterThan(q, vec2(0.))) && all(lessThan(q, vec2(1.)))) {
            vec4 h = textureLod(RippleField, q, 0.0);
            float connected = 1.0 - smoothstep(.42, .82, abs(basePos.y + CameraY - h.w));
            lift += connected * mix(h.x, h.y, WindowData.w);
        }
        relativePos.y += edge * lift;
    }
    gl_Position = ProjMat * ModelViewMat * vec4(relativePos, 1.0);
    vertexDistance = fog_distance(relativePos, FogShape);
    vec4 light = minecraft_sample_lightmap(Sampler2, UV2);
    shadedColor = Color * light;
    illumination = light.rgb;
    skyLight = clamp(float(UV2.y) / 240.0, 0.0, 1.0);
    texCoord = UV0;
}
