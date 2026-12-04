precision highp float;
varying vec2 vUv;
uniform sampler2D uFrom;
uniform sampler2D uTo;
uniform vec2 uTexel;
uniform float uSearchStep;

float luma(vec3 rgb) {
    return dot(rgb, vec3(0.2126, 0.7152, 0.0722));
}

float patchError(vec2 pixelOffset) {
    vec2 delta = pixelOffset * uTexel;
    vec2 bx = vec2(5.0 * uTexel.x, 0.0);
    vec2 by = vec2(0.0, 5.0 * uTexel.y);
    vec2 uv = vUv + delta;
    float center = abs(luma(texture2D(uFrom, vUv).rgb) - luma(texture2D(uTo, uv).rgb));
    float left = abs(luma(texture2D(uFrom, vUv - bx).rgb) - luma(texture2D(uTo, uv - bx).rgb));
    float right = abs(luma(texture2D(uFrom, vUv + bx).rgb) - luma(texture2D(uTo, uv + bx).rgb));
    float down = abs(luma(texture2D(uFrom, vUv - by).rgb) - luma(texture2D(uTo, uv - by).rgb));
    float up = abs(luma(texture2D(uFrom, vUv + by).rgb) - luma(texture2D(uTo, uv + by).rgb));
    return (center + left + right + down + up) * 0.2;
}

void main() {
    vec2 best = vec2(0.0);
    float cost = patchError(best);
    if (cost > 0.004) {
        for (int y = -2; y <= 2; ++y) {
            for (int x = -2; x <= 2; ++x) {
                vec2 motion = vec2(float(x), float(y)) * uSearchStep;
                float score = patchError(motion) + length(motion) * 0.0004;
                if (score < cost) {
                    best = motion;
                    cost = score;
                }
            }
        }
        for (int pass = 0; pass < 2; ++pass) {
            vec2 origin = best;
            float stride = pass == 0 ? 2.0 : 1.0;
            for (int y = -1; y <= 1; ++y) {
                for (int x = -1; x <= 1; ++x) {
                    vec2 motion = origin + vec2(float(x), float(y)) * stride;
                    float score = patchError(motion) + length(motion) * 0.0004;
                    if (score < cost) {
                        best = motion;
                        cost = score;
                    }
                }
            }
        }
    }
    gl_FragColor = vec4((best + 24.0) / 48.0, cost, 1.0);
}
