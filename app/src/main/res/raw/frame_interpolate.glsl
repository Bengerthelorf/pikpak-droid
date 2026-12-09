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
    vec4 f = texture2D(uForward, vUv);
    if (f.a < 0.5) {
        // A cut has no in-between image. Keep the nearer shot.
        gl_FragColor = uPhase < 0.5 ? texture2D(uA, vUv) : texture2D(uB, vUv);
        return;
    }
    vec3 b = texture2D(uBackward, vUv).rgb;
    vec2 moveForward = f.rg * 48.0 - 24.0;
    vec2 moveBackward = b.rg * 48.0 - 24.0;
    vec4 from = texture2D(uA, vUv);
    vec4 to = texture2D(uB, vUv);
    vec4 blend = mix(from, to, uPhase);
    float disagreement = length(moveForward + moveBackward);
    float displacement = max(length(moveForward), length(moveBackward));
    float confidence = (1.0 - smoothstep(0.8, 2.5, disagreement))
        * (1.0 - smoothstep(0.014, 0.05, max(f.b, b.b)))
        * (1.0 - smoothstep(8.0, 14.0, displacement));
    if (confidence <= 0.01) {
        gl_FragColor = blend;
        return;
    }
    vec2 uvA = vUv - moveForward * uPhase * uTexel;
    vec2 uvB = vUv - moveBackward * (1.0 - uPhase) * uTexel;
    vec2 border = 0.5 * uTexel;
    if (any(lessThan(min(uvA, uvB), border)) || any(greaterThan(max(uvA, uvB), 1.0 - border))) {
        gl_FragColor = blend;
        return;
    }
    vec4 warpedA = texture2D(uA, uvA);
    vec4 warpedB = texture2D(uB, uvB);
    vec3 delta = abs(warpedA.rgb - warpedB.rgb);
    float residual = max(delta.r, max(delta.g, delta.b));
    confidence *= 1.0 - smoothstep(0.025, 0.12, residual);
    gl_FragColor = mix(blend, mix(warpedA, warpedB, uPhase), confidence);
}
