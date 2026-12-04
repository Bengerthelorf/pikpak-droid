// Anime4K CNN x2 residuals, adapted to Media3 GLES.
// Copyright (c) 2019-2021 bloc97. MIT license in assets/licenses/anime4k_dog.txt.
precision highp float;
uniform sampler2D uInput;
uniform sampler2D uKernel;
uniform vec2 uTexel;
varying vec2 vUv;

float residual(vec2 subpixel) {
    vec2 point = clamp(subpixel, vec2(0.0), 2.0 / uTexel - 1.0);
    vec4 prediction = texture2D(uKernel, (floor(point * 0.5) + 0.5) * uTexel);
    vec2 parity = mod(point, 2.0);
    return mix(mix(prediction.x, prediction.y, parity.x), mix(prediction.z, prediction.w, parity.x), parity.y);
}

void main() {
    vec4 original = texture2D(uInput, vUv);
    vec2 coord = vUv * 2.0 / uTexel - 0.5;
    vec2 base = floor(coord), phase = fract(coord);
    float detail = mix(mix(residual(base), residual(base + vec2(1.0, 0.0)), phase.x),
        mix(residual(base + vec2(0.0, 1.0)), residual(base + vec2(1.0, 1.0)), phase.x), phase.y);
    gl_FragColor = vec4(clamp(original.rgb + detail, 0.0, 1.0), original.a);
}
