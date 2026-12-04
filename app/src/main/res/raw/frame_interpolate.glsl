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
    vec4 nearby = uPhase < 0.5 ? texture2D(uA, vUv) : texture2D(uB, vUv);
    gl_FragColor = mix(nearby, mix(warpedA, warpedB, uPhase), confidence);
}
