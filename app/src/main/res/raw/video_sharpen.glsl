precision highp float;
varying vec2 vUv;
uniform sampler2D uInput;
uniform vec2 uTexel;

float luma(vec3 color) {
    return dot(color, vec3(0.2126, 0.7152, 0.0722));
}

void main() {
    vec4 center = texture2D(uInput, vUv);
    vec2 dx = vec2(uTexel.x, 0.0);
    vec2 dy = vec2(0.0, uTexel.y);
    float y = luma(center.rgb);
    float left = luma(texture2D(uInput, vUv - dx).rgb);
    float right = luma(texture2D(uInput, vUv + dx).rgb);
    float down = luma(texture2D(uInput, vUv - dy).rgb);
    float up = luma(texture2D(uInput, vUv + dy).rgb);
    float detail = y - 0.25 * (left + right + down + up);
    float gate = smoothstep(2.0 / 255.0, 7.0 / 255.0, abs(detail));
    float gain = clamp(detail * gate * 0.45, -10.0 / 255.0, 10.0 / 255.0);
    float low = min(y, min(min(left, right), min(down, up)));
    float high = max(y, max(max(left, right), max(down, up)));
    float delta = clamp(y + gain, low - 2.0 / 255.0, high + 2.0 / 255.0) - y;
    float roomDown = min(center.r, min(center.g, center.b));
    float roomUp = 1.0 - max(center.r, max(center.g, center.b));
    gl_FragColor = vec4(center.rgb + clamp(delta, -roomDown, roomUp), center.a);
}
