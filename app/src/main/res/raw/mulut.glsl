// MuLUT two-stage S/D/Y inference. Model attribution is in assets/licenses/mulut.txt.
precision highp float;
varying vec2 vUv;
uniform sampler2D uOriginal;
uniform sampler2D uFeatures;
uniform sampler2D uLut;
uniform vec2 uTexel;
uniform int uStage;
uniform int uHighChroma;
uniform int uDetailOnly;

float luma(vec3 rgb) {
    return dot(rgb, vec3(0.2126, 0.7152, 0.0722));
}

float sampleValue(vec2 uv) {
    float value = uStage == 1 ? luma(texture2D(uOriginal, uv).rgb) : texture2D(uFeatures, uv).r;
    return floor(value * 255.0 + 0.5) / 16.0;
}

float tableValue(vec4 levels, int mode, vec2 phase) {
    vec2 point = vec2(levels.z * 17.0 + levels.w, levels.x * 17.0 + levels.y) + 0.5;
    if (uStage == 1) {
        vec3 weights = texture2D(uLut, point / 289.0).rgb;
        float value = mode == 0 ? weights.r : mode == 1 ? weights.g : weights.b;
        return value * 255.0 - 128.0;
    }
    vec2 subpixel = clamp(phase, 0.0, 3.0);
    float row = floor(subpixel.y);
    point.y += float(mode) * 289.0;
    vec2 dimensions = vec2(1156.0, 867.0);
    vec4 weights = texture2D(uLut, (point + vec2(row * 289.0, 0.0)) / dimensions);
    float fraction = subpixel.y - row;
    if (fraction > 0.0001 && row < 3.0) {
        vec4 nextRow = texture2D(uLut, (point + vec2((row + 1.0) * 289.0, 0.0)) / dimensions);
        weights = mix(weights, nextRow, fraction);
    }
    vec4 mask = max(vec4(0.0), 1.0 - abs(vec4(0.0, 1.0, 2.0, 3.0) - subpixel.x));
    return dot(weights, mask) * 255.0 - 128.0;
}

void order(inout float a, inout float b, inout vec4 da, inout vec4 db) {
    if (a < b) {
        float value = a;
        a = b;
        b = value;
        vec4 dimension = da;
        da = db;
        db = dimension;
    }
}

float simplex(vec4 values, int mode, vec2 phase) {
    vec4 p = floor(values);
    vec4 f = fract(values);
    vec4 a = vec4(1.0, 0.0, 0.0, 0.0);
    vec4 b = vec4(0.0, 1.0, 0.0, 0.0);
    vec4 c = vec4(0.0, 0.0, 1.0, 0.0);
    vec4 d = vec4(0.0, 0.0, 0.0, 1.0);
    order(f.x, f.y, a, b);
    order(f.z, f.w, c, d);
    order(f.x, f.z, a, c);
    order(f.y, f.w, b, d);
    order(f.y, f.z, b, c);
    return (1.0 - f.x) * tableValue(p, mode, phase)
        + (f.x - f.y) * tableValue(p + a, mode, phase)
        + (f.y - f.z) * tableValue(p + a + b, mode, phase)
        + (f.z - f.w) * tableValue(p + a + b + c, mode, phase)
        + f.w * tableValue(p + vec4(1.0), mode, phase);
}

// B-spline chroma reconstruction with sixteen taps in four bilinear reads.
vec3 colorSample(vec2 uv) {
    if (uHighChroma == 0) return texture2D(uOriginal, uv).rgb;
    vec2 pixel = uv / uTexel - 0.5;
    vec2 t = fract(pixel);
    vec2 n = 1.0 - t;
    vec2 w0 = n * n * n / 6.0;
    vec2 w1 = (4.0 - 6.0 * t * t + 3.0 * t * t * t) / 6.0;
    vec2 w2 = (1.0 + 3.0 * t + 3.0 * t * t - 3.0 * t * t * t) / 6.0;
    vec2 w3 = t * t * t / 6.0;
    vec2 lo = w0 + w1;
    vec2 hi = w2 + w3;
    vec2 a = (floor(pixel) - 0.5 + w1 / lo) * uTexel;
    vec2 b = (floor(pixel) + 1.5 + w3 / hi) * uTexel;
    vec3 p = mix(texture2D(uOriginal, a).rgb, texture2D(uOriginal, vec2(b.x, a.y)).rgb, hi.x);
    vec3 q = mix(texture2D(uOriginal, vec2(a.x, b.y)).rgb, texture2D(uOriginal, b).rgb, hi.x);
    return mix(p, q, hi.y);
}

// Compare the prediction against the same reduced input grid. The final pass
// adds only this learned detail to the original, preserving its resolution.
float modelBase(vec2 uv) {
    vec2 pixel = uv / uTexel - 0.5;
    vec2 p = (floor(pixel) + 0.5) * uTexel;
    vec2 t = fract(pixel);
    vec3 a = texture2D(uOriginal, p).rgb;
    vec3 b = texture2D(uOriginal, p + vec2(uTexel.x, 0.0)).rgb;
    vec3 c = texture2D(uOriginal, p + vec2(0.0, uTexel.y)).rgb;
    vec3 d = texture2D(uOriginal, p + uTexel).rgb;
    return luma(mix(mix(a, b, t.x), mix(c, d, t.x), t.y));
}

void main() {
    if (uStage == 3) {
        vec3 color = colorSample(vUv);
        float detail = texture2D(uFeatures, vUv).r * 2.0 - 256.0 / 255.0;
        gl_FragColor = vec4(clamp(color + detail, 0.0, 1.0), 1.0);
        return;
    }
    vec2 pixel = vUv / uTexel;
    vec2 origin = (floor(pixel) + 0.5) * uTexel;
    vec2 phase = fract(pixel) * 4.0 - 0.5;
    phase.y = 3.0 - phase.y;
    float sum = 0.0;
    for (int turn = 0; turn < 4; ++turn) {
        vec2 dx = vec2(uTexel.x, 0.0);
        vec2 dy = vec2(0.0, -uTexel.y);
        vec2 p = phase;
        if (turn == 1) {
            dx = vec2(0.0, -uTexel.y);
            dy = vec2(-uTexel.x, 0.0);
            p = vec2(phase.y, 3.0 - phase.x);
        } else if (turn == 2) {
            dx = -dx;
            dy = -dy;
            p = 3.0 - phase;
        } else if (turn == 3) {
            dx = vec2(0.0, uTexel.y);
            dy = vec2(uTexel.x, 0.0);
            p = vec2(3.0 - phase.y, phase.x);
        }
        float a = sampleValue(origin);
        vec4 s = vec4(a, sampleValue(origin + dx), sampleValue(origin + dy), sampleValue(origin + dx + dy));
        vec4 d = vec4(a, sampleValue(origin + 2.0 * dx), sampleValue(origin + 2.0 * dy),
            sampleValue(origin + 2.0 * (dx + dy)));
        vec4 y = vec4(a, s.w, sampleValue(origin + 2.0 * dx + dy), sampleValue(origin + dx + 2.0 * dy));
        sum += simplex(s, 0, p) + simplex(d, 1, p) + simplex(y, 2, p);
    }
    if (uStage == 1) {
        float feature = floor(clamp(sum / 12.0 + 127.0, 0.0, 255.0) + 0.5) / 255.0;
        gl_FragColor = vec4(feature, 0.0, 0.0, 1.0);
    } else {
        float brightness = clamp(sum / (3.0 * 255.0), 0.0, 1.0);
        if (uDetailOnly == 1) {
            float detail = 128.0 / 255.0 + (brightness - modelBase(vUv)) * 0.5;
            gl_FragColor = vec4(clamp(detail, 0.0, 1.0), 0.0, 0.0, 1.0);
        } else {
            vec3 color = colorSample(vUv);
            gl_FragColor = vec4(clamp(color + (brightness - luma(color)), 0.0, 1.0), 1.0);
        }
    }
}
