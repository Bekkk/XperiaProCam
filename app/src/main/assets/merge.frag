#version 300 es
// =====================================================================================================
//  merge.frag — многокадровое слияние (HDR-брекетинг / Night) с аддитивным смешиванием в RGBA16F.
//  Один проход на кадр: выход (rgb·w, w); итог = Σrgb·w / Σw.
//  Вход: Y (R8) и VU (RG8, NV21) каждого кадра в полном разрешении; поле смещений тайлов (RG16F).
//  Все кадры приводятся к радиометрии опорного: rgbLinear / uGain, uGain = экспозиция_кадра / экспозиция_опорного.
// =====================================================================================================
precision highp float;

uniform sampler2D uRefY;
uniform sampler2D uRefVU;
uniform sampler2D uAltY;
uniform sampler2D uAltVU;
uniform sampler2D uOffsets;   // (dx, dy) в пикселях полного разрешения, сетка тайлов
uniform vec2  uSize;          // размер кадра (px)
uniform vec2  uTiles;         // число тайлов по X и Y
uniform float uTileSize;      // размер тайла в полном разрешении (px)
uniform float uGain;          // экспозиция кадра относительно опорного
uniform int   uIsRef;         // 1 — проход опорного кадра
uniform float uNoise;         // масштаб шума (≈ sqrt(ISO/100))

out vec4 fragColor;

const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

// Camera2 YUV_420_888 — JFIF (BT.601, полный диапазон)
vec3 yuvToRgb(float y, vec2 vu) {
    float v = vu.x - 0.5;
    float u = vu.y - 0.5;
    return vec3(y + 1.402 * v, y - 0.344136 * u - 0.714136 * v, y + 1.772 * u);
}

vec3 srgbToLinear(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), c));
}

vec3 sampleEncoded(sampler2D ty, sampler2D tvu, vec2 px) {
    vec2 uv = px / uSize;
    return yuvToRgb(texture(ty, uv).r, texture(tvu, uv).rg);
}

float localLuma(sampler2D ty, sampler2D tvu, vec2 px, float gain) {
    float s = dot(srgbToLinear(sampleEncoded(ty, tvu, px)), LUMA)
        + dot(srgbToLinear(sampleEncoded(ty, tvu, px + vec2(1.5, 0.0))), LUMA)
        + dot(srgbToLinear(sampleEncoded(ty, tvu, px - vec2(1.5, 0.0))), LUMA)
        + dot(srgbToLinear(sampleEncoded(ty, tvu, px + vec2(0.0, 1.5))), LUMA)
        + dot(srgbToLinear(sampleEncoded(ty, tvu, px - vec2(0.0, 1.5))), LUMA);
    return s * 0.2 / gain;
}

float clipWeight(vec3 encoded) {
    float m = max(encoded.r, max(encoded.g, encoded.b));
    return smoothstep(0.90, 0.98, m);
}

void main() {
    vec2 p = gl_FragCoord.xy;
    vec3 refEnc = sampleEncoded(uRefY, uRefVU, p);
    float refClip = clipWeight(refEnc);

    if (uIsRef == 1) {
        float w = max(1.0 - refClip, 0.02);          // в пересвете опорный кадр почти не участвует
        fragColor = vec4(srgbToLinear(refEnc) * w, w);
        return;
    }

    // Смещение: билинейная интерполяция между центрами тайлов
    vec2 off = texture(uOffsets, p / (uTileSize * uTiles)).rg;
    vec2 q = p + off;
    if (q.x < 0.0 || q.y < 0.0 || q.x > uSize.x || q.y > uSize.y) { fragColor = vec4(0.0); return; }

    vec3 altEnc = sampleEncoded(uAltY, uAltVU, q);
    vec3 alt = srgbToLinear(altEnc) / uGain;
    float altClip = clipWeight(altEnc);

    // Робастность: сравнение локальной яркости с опорным в единой радиометрии
    float lr = localLuma(uRefY, uRefVU, p, 1.0);
    float la = localLuma(uAltY, uAltVU, q, uGain);
    float tol = uNoise * (0.03 * sqrt(max(lr, 1e-5)) + 0.006) * (1.0 + 0.5 / sqrt(max(uGain, 0.05)));
    float d = (la - lr) / (3.0 * tol);
    float robust = mix(exp(-d * d), 1.0, refClip);   // где опорный пересвечен — доверяем короткому кадру

    // Вес по экспозиции: больше света — меньше шума (для коротких кадров — меньше вес)
    float expW = clamp(pow(uGain, 1.5), 0.05, 4.0);
    // Самый короткий кадр — единственный источник данных в светах: даже при частичном клиппинге
    // одного канала его вклад остаётся больше вклада полностью пересвеченного опорного.
    float clipFloor = uGain < 0.99 ? 0.3 * refClip : 0.0;
    float w = expW * max(1.0 - altClip, clipFloor) * robust;
    fragColor = vec4(alt * w, w);
}
