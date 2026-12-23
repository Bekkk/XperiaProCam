#version 300 es
// log2-яркость слитого кадра в 1/8 разрешения (база для локального тонмаппинга, далее mipmap).
precision highp float;
uniform sampler2D uAcc;
uniform vec2 uSrcSize;
out vec4 fragColor;
const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

float logLumAt(vec2 px) {
    vec4 a = texture(uAcc, px / uSrcSize);
    vec3 c = a.rgb / max(a.a, 1e-4);
    return log2(max(dot(c, LUMA), 1e-5));
}

void main() {
    vec2 p = gl_FragCoord.xy * 8.0;
    float s = logLumAt(p + vec2(-2.0, -2.0)) + logLumAt(p + vec2(2.0, -2.0))
            + logLumAt(p + vec2(-2.0, 2.0)) + logLumAt(p + vec2(2.0, 2.0));
    fragColor = vec4(s * 0.25, 0.0, 0.0, 1.0);
}
