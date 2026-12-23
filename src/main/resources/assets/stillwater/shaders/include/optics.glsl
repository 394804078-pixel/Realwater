// Triangular folds projected on the submerged receiver. Both spatial axes
// repeat at 256 blocks. The three phase vectors loop at 256 seconds.
float caustics(vec2 p, float t, float pixel) {
    float phase = t * (6.2831853 / 256.0);
    vec2 bent = (6.2831853 / 256.0) * (mat2(95., -62., 44., 117.) * p);
    p += .21 * sin(bent + phase * vec2(43., -37.));
    p += .085 * sin(2. * bent.yx + phase * vec2(-55., 66.));
    vec3 v = vec3(p * .875, t * .15625);
    mat3 m = mat3(-2., -1., 2.,  3., -2., 1.,  1., 2., 2.);
    vec3 a = m * v * .5;
    vec3 b = m * a * .5;
    vec3 c = m * b * .5;
    float f = min(length(.5 - fract(a)), min(length(.5 - fract(b)), length(.5 - fract(c))));
    float intensity = pow(max(0.0, f), 7.0) * 53.0;
    return intensity * (1.0 - smoothstep(.026, .16, pixel));
}

vec3 waterMist(float light) {
    return mix(vec3(.0007, .003, .005), vec3(.002, .165, .223), light * light);
}

vec3 underwaterColor(vec3 color, float path, float light) {
    vec3 attenuation = exp(-vec3(.29, .125, .085) * path);
    vec3 balanced = color * vec3(.90, 1.25, .98);
    return mix(waterMist(light), balanced, attenuation);
}
