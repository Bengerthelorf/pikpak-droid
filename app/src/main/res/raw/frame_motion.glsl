precision highp float;
varying vec2 vUv;
uniform sampler2D uFrom;
uniform sampler2D uTo;
uniform vec2 uTexel;
uniform float uSearchStep;

float luma(vec3 rgb) {
    return dot(rgb, vec3(0.2126, 0.7152, 0.0722));
}

struct Patch {
    float center;
    float left;
    float right;
    float down;
    float up;
};

Patch samplePatch(sampler2D frame, vec2 uv) {
    vec2 dx = vec2(5.0 * uTexel.x, 0.0);
    vec2 dy = vec2(0.0, 5.0 * uTexel.y);
    return Patch(
        luma(texture2D(frame, uv).rgb),
        luma(texture2D(frame, uv - dx).rgb),
        luma(texture2D(frame, uv + dx).rgb),
        luma(texture2D(frame, uv - dy).rgb),
        luma(texture2D(frame, uv + dy).rgb)
    );
}

float patchError(Patch source, vec2 pixelOffset) {
    Patch target = samplePatch(uTo, vUv + pixelOffset * uTexel);
    return (abs(source.center - target.center) + abs(source.left - target.left)
        + abs(source.right - target.right) + abs(source.down - target.down)
        + abs(source.up - target.up)) * 0.2;
}

float sceneChange() {
    float changed = 0.0;
    float total = 0.0;
    for (int y = 1; y <= 3; ++y) {
        for (int x = 1; x <= 3; ++x) {
            vec2 uv = vec2(float(x), float(y)) * 0.25;
            vec3 delta = abs(texture2D(uFrom, uv).rgb - texture2D(uTo, uv).rgb);
            float difference = dot(delta, vec3(0.333333));
            changed += step(0.24, difference);
            total += difference;
        }
    }
    return step(7.0, changed) * step(2.7, total);
}

void main() {
    if (sceneChange() > 0.5) {
        gl_FragColor = vec4(0.5, 0.5, 0.0, 0.0);
        return;
    }
    Patch source = samplePatch(uFrom, vUv);
    vec2 best = vec2(0.0);
    float cost = patchError(source, best);
    if (cost > 0.004) {
        for (int y = -2; y <= 2; ++y) {
            for (int x = -2; x <= 2; ++x) {
                vec2 motion = vec2(float(x), float(y)) * uSearchStep;
                float score = patchError(source, motion) + length(motion) * 0.0004;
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
                    float score = patchError(source, motion) + length(motion) * 0.0004;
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
