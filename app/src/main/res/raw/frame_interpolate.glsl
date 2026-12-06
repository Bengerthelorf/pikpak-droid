precision highp float;
varying vec2 vUv;
uniform sampler2D uA;
uniform sampler2D uB;
uniform sampler2D uForward;
uniform sampler2D uBackward;
uniform vec2 uTexel;
uniform float uPhase;

void main() {
    if (uPhase < 0.0) {
        gl_FragColor = texture2D(uA, vUv);
        return;
    }
    vec3 f = texture2D(uForward, vUv).rgb;
    vec3 b = texture2D(uBackward, vUv).rgb;
    vec2 moveForward = f.rg * 48.0 - 24.0;
    vec2 moveBackward = b.rg * 48.0 - 24.0;
    float disagreement = length(moveForward + moveBackward);
    float confidence = (1.0 - smoothstep(2.0, 7.0, disagreement))
        * (1.0 - smoothstep(0.06, 0.18, max(f.b, b.b)));
    vec4 warpedA = texture2D(uA, vUv - moveForward * uPhase * uTexel);
    vec4 warpedB = texture2D(uB, vUv - moveBackward * (1.0 - uPhase) * uTexel);
    vec4 from = texture2D(uA, vUv);
    vec4 to = texture2D(uB, vUv);
    vec3 delta = abs(from.rgb - to.rgb);
    float difference = max(delta.r, max(delta.g, delta.b));
    // Blend similar colors gently when matching fails and keep strong edges from the nearer frame.
    float fallbackBlend = 1.0 - smoothstep(0.12, 0.35, difference);
    vec4 nearer = uPhase < 0.5 ? from : to;
    vec4 fallback = mix(nearer, mix(from, to, uPhase), fallbackBlend);
    gl_FragColor = mix(fallback, mix(warpedA, warpedB, uPhase), confidence);
}
