#version 150

#moj_import <fog.glsl>
#moj_import <stillwater:optics.glsl>
uniform float CameraY;
uniform sampler2D RippleField;
uniform sampler2D FlowField;
uniform vec4 WindowData;
in vec2 fallData;
flat in int falling;

uniform sampler2D Sampler0;
uniform sampler2D SceneColor;
uniform sampler2D SceneDepth;
uniform mat4 WorldToClip;
uniform mat4 ClipToWorld;
uniform vec4 ColorModulator;
uniform float FogStart;
uniform float FogEnd;
uniform vec4 FogColor;
uniform vec3 SkyColor;
uniform vec3 SunDir;
uniform vec3 Weather; // Rain, skylight dimension, eye in water
uniform vec4 Waves;   // Wrapped camera XZ, time and amplitude

in vec3 relativePos;
in vec3 basePos;
in vec4 shadedColor;
in vec2 texCoord;
in vec3 illumination;
in float skyLight;
in float vertexDistance;
flat in int water;
flat in vec2 flow;
out vec4 fragColor;

const float K = 6.28318530718 / 256.0;
const float IOR = 1.333;

float sat(float x) { return clamp(x, 0.0, 1.0); }
vec3 toLinear(vec3 c) { return c * c; }
vec3 readColor(vec2 uv) { return toLinear(textureLod(SceneColor, uv, 0.0).rgb); }
float depthAt(vec2 uv) { return textureLod(SceneDepth, uv, 0.0).r; }
vec3 positionAt(vec2 uv) {
    vec4 p = ClipToWorld * vec4(vec3(uv, depthAt(uv)) * 2.0 - 1.0, 1.0);
    return p.xyz / p.w;
}
float edgeFade(vec2 uv) {
    vec2 edge = min(uv, 1.0 - uv);
    return smoothstep(0.001, 0.016, min(edge.x, edge.y));
}

// Analytic slopes: longer gravity waves move faster, the short ripples
// disappear as they become smaller than a pixel. All harmonics tile in XZ.
vec2 slope(vec2 p, vec2 harmonic, float speed, float steepness, float pixel) {
    float phase = K * (dot(harmonic, p) - speed * Waves.z);
    float rolloff = 1.0 - smoothstep(1.0, 3.7, pixel * K * length(harmonic));
    return normalize(harmonic) * (cos(phase) + 0.16 * cos(phase * 2.0)) * steepness * rolloff;
}

vec2 waveSlopes(vec2 p, float pixel, vec2 velocity) {
    // Low-frequency phase modulation breaks up parallel wave fronts.
    vec2 bend = sin(K * (mat2(56.0, -33.0, 19.0, 48.0) * p + vec2(-71.0, 64.0) * Waves.z));
    p += bend * 0.21;
    vec2 s = slope(p, vec2(24, 13), 90.0, .014, pixel)
           + slope(p, vec2(-17, 39), 121.0, .013, pixel)
           + slope(p, vec2(63, -7), 148.0, .011, pixel)
           + slope(p, vec2(88, 57), 196.0, .023, pixel);
    p += s * .78;
    s += slope(p, vec2(148, 37), 244.0, .023, pixel)
       + slope(p, vec2(-62, 181), 255.0, .020, pixel)
       + slope(p, vec2(269, -126), 329.0, .019, pixel)
       + slope(p, vec2(128, 371), 356.0, .017, pixel);
    vec2 fine = p + .35 * s;
    s += slope(fine, vec2(489, 148), 438.0, .014, pixel)
       + slope(fine, vec2(-375, 559), 506.0, .012, pixel)
       + slope(fine, vec2(846, -76), 534.0, .010, pixel)
       + slope(fine, vec2(529, 1007), 654.0, .009, pixel)
       + slope(fine, vec2(1765, 265), 811.0, .007, pixel);
    // Two overlapping, short advective phases avoid stretching indefinitely
    // when the velocity field changes direction around a corner.
    float speed = min(1.0, length(velocity) * .48);
    if (speed > .001) {
        float phase = fract(Waves.z * .5);
        float nextPhase = fract(phase + .5);
        vec2 a = p - velocity * (phase * 2.0 - 1.0);
        vec2 b = p - velocity * (nextPhase * 2.0 - 1.0);
        vec2 aSlope = slope(a, vec2(342, 83), 57., .07, pixel) + slope(a, vec2(-73, 288), 30., .08, pixel);
        vec2 bSlope = slope(b, vec2(342, 83), 57., .07, pixel) + slope(b, vec2(-73, 288), 30., .08, pixel);
        s += speed * mix(bSlope, aSlope, 1.0 - abs(2.0 * phase - 1.0));
    }
    return s * (Waves.w + 0.62 * Weather.x);
}

// Screen-space ray against the pre-water depth buffer. Do the march in
// homogeneous coordinates and only unproject the final candidate.
vec4 reflectionHit(vec3 start, vec3 ray) {
    vec4 origin = WorldToClip * vec4(start, 1.0);
    vec4 direction = WorldToClip * vec4(ray, 0.0);
    float nearT = 0.0;
    float t = 0.10 + 0.007 * vertexDistance;
    for (int i = 0; i < 29; ++i) {
        vec4 h = origin + direction * t;
        if (h.w < 0.05) break;
        vec3 uvz = 0.5 + 0.5 * h.xyz / h.w;
        if (any(lessThan(uvz.xy, vec2(0.0))) || any(greaterThan(uvz, vec3(1.0)))) break;
        if (depthAt(uvz.xy) < uvz.z) {
            float farT = t;
            for (int j = 0; j < 6; ++j) {
                float mid = (nearT + farT) * 0.5;
                vec4 m = origin + direction * mid;
                vec3 q = 0.5 + 0.5 * m.xyz / m.w;
                if (depthAt(q.xy) < q.z) farT = mid;
                else nearT = mid;
            }
            vec4 hit = origin + direction * farT;
            vec2 uv = 0.5 + 0.5 * hit.xy / hit.w;
            vec3 target = positionAt(uv);
            float miss = distance(target, start + ray * farT);
            float valid = 1.0 - smoothstep(.25 + .025*t, .8 + .13*t, miss);
            return vec4(readColor(uv), valid * edgeFade(uv));
        }
        nearT = t;
        t = t * 1.204 + .075;
    }
    return vec4(0.0);
}

// Snell refraction with a conservative screen-space travel distance. Do not
// sample a foreground object, or bend the skyline down into the water.
vec2 refractedUv(vec2 uv, vec3 ray, float path, vec3 n) {
    vec4 clip = WorldToClip * vec4(relativePos + ray * min(path, 3.5), 1.0);
    if (clip.w < .05) return uv;
    vec2 offset = .5 + .5 * clip.xy / clip.w - uv;
    offset *= min(1.0, .055 / max(.001, length(offset)));
    vec2 target = uv + offset * edgeFade(uv);
    if (edgeFade(target) < .001) return uv;
    vec3 behind = positionAt(target) - relativePos;
    float guard = smoothstep(.01, .20, -dot(n, behind));
    if (Weather.z < .5 && depthAt(target) >= 1.0) guard = 0.0;
    return uv + offset * (edgeFade(uv) * edgeFade(target) * guard);
}

// Dielectric Fresnel for unpolarized light, including total internal reflection.
float fresnel(float cosI, float eta) {
    float sinT2 = eta * eta * (1.0 - cosI * cosI);
    if (sinT2 >= 1.0) return 1.0;
    float cosT = sqrt(1.0 - sinT2);
    float rs = (eta * cosI - cosT) / (eta * cosI + cosT);
    float rp = (eta * cosT - cosI) / (eta * cosT + cosI);
    return (rs * rs + rp * rp) * 0.5;
}

vec3 skyRadiance(vec3 ray, float sky, float sun) {
    vec3 horizon = mix(FogColor.rgb, SkyColor, .38);
    vec3 ambient = mix(horizon, SkyColor * vec3(.88, .95, 1.02), sqrt(sat(ray.y)));
    vec3 radiance = mix(toLinear(illumination * vec3(.14, .21, .26)), toLinear(ambient), sky);
    float towards = sat(dot(ray, SunDir));
    float dusk = 1.0 - smoothstep(0.0, .42, SunDir.y);
    radiance += vec3(1., .37, .095) * sun * dusk * pow(towards, 6.0) * .68;
    return radiance;
}

// Sample the two simulation time levels and differentiate in metres, not texels.
float heightAt(vec2 q) {
    vec2 h = textureLod(RippleField, q, 0.0).xy;
    return mix(h.x, h.y, WindowData.w);
}

void readField(out vec2 gradient, out vec2 velocity, out float foam, out vec2 profile) {
    profile = vec2(0.);
    gradient = vec2(0.0);
    velocity = flow * 2.35;
    foam = 0.0;
    vec2 q = (basePos.xz + WindowData.xy) / max(WindowData.z, 1.0);
    if (WindowData.z < .5 || any(lessThan(q, vec2(0.))) || any(greaterThan(q, vec2(1.)))) return;
    vec4 h = textureLod(RippleField, q, 0.0);
    float connected = 1.0 - smoothstep(.43, .84, abs(basePos.y + CameraY - h.w));
    float fade = connected * smoothstep(0., .07, min(min(q.x, q.y), min(1.-q.x, 1.-q.y)));
    vec4 current = textureLod(FlowField, q, 0.0);
    velocity = mix(velocity, current.xy, fade);
    vec2 cell = vec2(1.0 / float(textureSize(RippleField, 0).x), 0.);
    vec4 around = vec4(heightAt(q + cell), heightAt(q - cell),
                       heightAt(q + cell.yx), heightAt(q - cell.yx));
    float height = mix(h.x, h.y, WindowData.w);
    gradient = 2.0 * fade * (around.xz - around.yw);
    // Local curvature controls how the moving sheet focuses transmitted light.
    profile = vec2(height, 4.0 * height - dot(around, vec4(1.))) * fade;
    foam = fade * sat(h.z + .45 * current.z);
}

// Same fluid parcel reaches each lower block after a shorter interval.
// Solve distance = v0*t + g*t*t/2 with a lip speed of 1.5 blocks/s.
vec3 fallingSheet(vec2 p, out float froth) {
    float t = (sqrt(2.25 + 19.62 * max(0., fallData.x)) - 1.5) / 9.81;
    float along = t - Waves.z;
    float across = (p.x + p.y) * 6.2831853;
    float a = sin(3.0 * across + 6.2831853 * 2.0 * along);
    float b = sin(7.0 * across + 6.2831853 * 4.0 * along + 1.4 * a);
    float c = sin(14.0 * across - 6.2831853 * 8.0 * along + b);
    float tumble = sin(6.2831853 * 12.0 * along + 2.0 * b + a);
    float strands = smoothstep(-.55, 1.75, .72 * a + b + .42 * c + .36 * tumble);
    float bubbles = smoothstep(.3, 1.0, fallData.y + .16 * a + .15 * b) * (.42 + .23 * c);
    froth = sat((.055 + .45 * strands) * smoothstep(0., 1.5, fallData.x + .25) + bubbles);
    return vec3(.19 * b + .085 * c, .12 * tumble + .075 * a, .18 * a + .12 * c);
}

void main() {
    if (water == 0) {
        vec4 block = texture(Sampler0, texCoord) * shadedColor * ColorModulator;
        fragColor = linear_fog(block, vertexDistance, FogStart, FogEnd, FogColor);
        return;
    }

    vec2 uv = gl_FragCoord.xy / vec2(textureSize(SceneColor, 0));
    vec3 incident = normalize(relativePos);
    vec3 dx = dFdx(basePos);
    vec3 dy = dFdy(basePos);
    vec3 face = normalize(cross(dx, dy));
    if (dot(face, incident) > 0.0) face = -face;
    bool submerged = Weather.z > .5;
    float side = 1.0 - smoothstep(.32, .78, abs(face.y));
    vec2 simSlope, velocity, profile;
    float froth;
    readField(simSlope, velocity, froth, profile);
    float speed = sat(length(velocity) / 2.35);
    float pixel = max(length(dx), length(dy));
    vec2 p = relativePos.xz + Waves.xy;
    float disturbed = smoothstep(.005, .060, length(simSlope));
    vec2 grad = waveSlopes(p, pixel, velocity) * (1. - .58 * disturbed)
              + simSlope * (3.65 / (1.0 + 3.0 * length(simSlope)));
    vec3 offset = vec3(grad.x, 0.0, grad.y) * sign(face.y);
    if (side > 0.0 || falling == 1) {
        float streaks = 0.0;
        vec3 vertical = vec3(grad.x, grad.x + grad.y, grad.y);
        if (falling == 1) {
            vertical = fallingSheet(p, streaks);
            froth = max(froth, streaks);
        }
        offset = mix(offset, vertical, side);
    }
    vec3 n = normalize(face - offset);
    float cosI = sat(-dot(n, incident));
    float eta = submerged ? IOR : 1.0 / IOR;
    float reflectance = fresnel(cosI, eta);
    vec3 reflected = reflect(incident, n);
    vec3 refracted = refract(incident, n, eta);
    vec3 plain = refract(incident, face, eta);
    // Preserve fine ripple displacement while reducing large-angle screen-edge artifacts.
    vec3 transmitted = incident + (refracted - plain) * .94 + (plain - incident) * .19;
    vec3 floor0 = positionAt(uv);
    float straightPath = length(floor0 - relativePos);
    vec2 through = refractedUv(uv, transmitted, straightPath, face);
    vec3 floorPos = positionAt(through);
    float path = min(length(floorPos - relativePos), 48.0);
    float depth = max(0.0, relativePos.y - floorPos.y);
    float shore = max(0.0, relativePos.y - floor0.y);

    float sky = smoothstep(.26, 1.0, skyLight) * Weather.y;
    float sun = sky * (1.0 - Weather.x) * smoothstep(-.08, .11, SunDir.y);
    vec4 hit = reflectionHit(relativePos + .025 * face, reflected);
    vec3 environment = skyRadiance(reflected, sky, sun);
    vec3 radiance = readColor(through);

    if (submerged) {
        // Most rays near the horizon see the underwater side of the surface as a mirror.
        float daylight = sky * dot(illumination, vec3(.25, .5, .25));
        vec3 haze = waterMist(daylight);
        float angle = sat(-reflected.y);
        vec3 floorLight = haze * (.52 + .72 * angle + 2.7 * pow(angle, 5.));
        floorLight += vec3(.025, .064, .047) * sun * (1. + 1.8 * grad.y);
        vec3 mirrored = underwaterColor(hit.rgb, min(32., vertexDistance + 3.), daylight);
        vec3 bounce = mix(floorLight, mirrored, hit.a);
        vec3 window = depthAt(through) > .99999 ? toLinear(SkyColor) * sky : radiance;
        window += vec3(1., .94, .75) * pow(sat(dot(refracted, SunDir)), 335.) * sun;
        window = underwaterColor(window, vertexDistance * .6, daylight);
        vec3 color = mix(window, bounce, reflectance);
        color = mix(color, haze, 1.0 - exp(-.047 * vertexDistance));
        fragColor = vec4(sqrt(max(color, vec3(0.0))), 1.0);
        return;
    }

    // Wavelength-dependent Beer-Lambert attenuation in linear light.
    vec3 transmittance = exp(-vec3(.49, .195, .136) * path);
    vec3 scattering = toLinear(illumination * vec3(.027, .274, .352));
    vec2 bed = floorPos.xz + Waves.xy + SunDir.xz * depth * .67;
    float lens = caustics(bed, Waves.z, pixel) * exp(-.23 * depth) * sun * (1.0 - side);
    radiance *= 1.0 + vec3(1.12, 1.04, .91) * lens;
    float focusing = clamp(profile.y * 29.0, -.4, .85) * sun;
    vec3 transmittedColor = mix(scattering, radiance * (1.0 + focusing), transmittance);

    vec3 reflectedColor = mix(environment, hit.rgb, hit.a);
    float alignment = sat(dot(SunDir, reflected));
    vec3 sunlight = mix(vec3(1., .38, .10), vec3(1., .92, .75), smoothstep(.02, .57, SunDir.y));
    float glint = pow(alignment, 1100.0) * 21.0 + pow(alignment, 103.0) * 1.68;
    reflectedColor += sunlight * glint * sun * (1.0 - hit.a);
    vec3 color = mix(transmittedColor, reflectedColor, reflectance);
    // Breaking crests pick up skylight. Use displacement from the solver,
    // including returning waves and interference at walls.
    float crest = clamp(profile.x * 31. + profile.y * 22., -.6, .9);
    color *= 1.0 + .45 * crest;
    color += toLinear(illumination) * vec3(.052, .095, .112) * max(crest, 0.0);

    // A fine broken rim only where the water actually meets a solid surface.
    float foam = (1.0 - smoothstep(.025, .19, shore)) * smoothstep(.018, .085, length(grad));
    foam *= smoothstep(.005, .07, straightPath) * (1.0 - side) * (.32 + .55 * speed);
    if (froth > .001) {
        vec2 frothPos = p + .38 * grad + .14 * sin(p.yx * 12. + K * 321. * Waves.z);
        if (falling == 1) frothPos += vec2(fallData.x * .83, .0);
        float bubble = .5 + .5 * sin(dot(frothPos, vec2(33., 18.)) + K * 266. * Waves.z)
                           * cos(dot(frothPos, vec2(22., -38.)) + 21. * grad.x);
        foam = max(foam, sat(froth * (.17 + 1.05 * bubble)));
    }
    color = mix(color, toLinear(illumination * vec3(.81, .91, .93)), foam);
    // A soft shoulder preserves warm highlights on the LDR target.
    vec3 excess = max(color - .8, vec3(0.));
    color = min(color, vec3(.8)) + .2 * (1.0 - exp(-5.0 * excess));
    fragColor = linear_fog(vec4(sqrt(max(color, vec3(0.0))), 1.0), vertexDistance, FogStart, FogEnd, FogColor);
}
