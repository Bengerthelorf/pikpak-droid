// Anime4K v3.2 Upscale_DoG_x2 by bloc97, adapted to Media3 GLES.
// Copyright (c) 2019-2021 bloc97. MIT license in assets/licenses/anime4k_dog.txt.
precision highp float;
uniform sampler2D uInput;
uniform sampler2D uKernel;
uniform vec2 uTexel;
uniform int uStage;
uniform float uStrength;
varying vec2 vUv;

float luma(vec3 rgb) {
    return dot(rgb, vec3(0.299, 0.587, 0.114));
}

// Cubic B-spline interpolation using four bilinear texture reads.
vec4 cubicSample(vec2 uv) {
    vec2 pixel = uv / uTexel - 0.5;
    vec2 t = fract(pixel);
    vec2 one = 1.0 - t;
    vec2 w0 = one * one * one / 6.0;
    vec2 w1 = (4.0 - 6.0*t*t + 3.0*t*t*t) / 6.0;
    vec2 w2 = (1.0 + 3.0*t + 3.0*t*t - 3.0*t*t*t) / 6.0;
    vec2 w3 = t*t*t / 6.0;
    vec2 low = w0 + w1, high = w2 + w3;
    vec2 a = (floor(pixel) - 0.5 + w1/low) * uTexel;
    vec2 b = (floor(pixel) + 1.5 + w3/high) * uTexel;
    return mix(mix(texture2D(uInput,a), texture2D(uInput,vec2(b.x,a.y)), high.x),
               mix(texture2D(uInput,vec2(a.x,b.y)), texture2D(uInput,b), high.x), high.y);
}
// Blend the four subpixel residuals of the upstream 2x network onto the target grid.
float residual(vec2 subpixel) {
    vec2 xy = clamp(subpixel, vec2(0.0), 2.0/uTexel - 1.0);
    vec4 features = texture2D(uKernel, (floor(xy * 0.5) + 0.5) * uTexel);
    vec2 parity = mod(xy, 2.0);
    return mix(mix(features.x,features.y,parity.x), mix(features.z,features.w,parity.x), parity.y);
}
void main() {
    vec4 center = texture2D(uInput, vUv);
    if (uStage == 4) {
        gl_FragColor = cubicSample(vUv);
    } else if (uStage == 5) {
        vec2 coord = vUv * 2.0 / uTexel - 0.5;
        vec2 p = floor(coord), t = fract(coord);
        float d = mix(mix(residual(p),residual(p+vec2(1,0)),t.x),
                      mix(residual(p+vec2(0,1)),residual(p+vec2(1,1)),t.x),t.y);
        gl_FragColor = vec4(clamp(center.rgb+d,0.0,1.0),center.a);
    } else if (uStage == 0) {
        gl_FragColor = center;
    } else if (uStage == 1) {
        vec2 dx = vec2(uTexel.x, 0.0);
        float a = luma(texture2D(uInput, vUv - dx).rgb);
        float b = luma(center.rgb);
        float c = luma(texture2D(uInput, vUv + dx).rgb);
        float outer = luma(texture2D(uInput, vUv - 2.0*dx).rgb) + luma(texture2D(uInput, vUv + 2.0*dx).rgb);
        float blur = 0.06136*outer + 0.24477*(a+c) + 0.38774*b;
        gl_FragColor = vec4(blur, min(b,min(a,c)), max(b,max(a,c)), 1.0);
    } else if (uStage == 2) {
        vec2 dy = vec2(0.0, uTexel.y);
        vec3 a = texture2D(uInput, vUv - dy).rgb;
        vec3 c = texture2D(uInput, vUv + dy).rgb;
        float outer = texture2D(uInput, vUv - 2.0*dy).r + texture2D(uInput, vUv + 2.0*dy).r;
        float blur = 0.06136*outer + 0.24477*(a.r+c.r) + 0.38774*center.r;
        gl_FragColor = vec4(blur, min(center.g,min(a.g,c.g)), max(center.b,max(a.b,c.b)), 1.0);
    } else {
        vec3 kernel = texture2D(uKernel, vUv).rgb;
        float y = luma(center.rgb);
        float sharpened = clamp(y + uStrength*(y - kernel.r), kernel.g, kernel.b);
        gl_FragColor = vec4(center.rgb + (sharpened - y), center.a);
    }
}
