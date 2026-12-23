#version 300 es
// =====================================================================================================
//  photo_finish.frag — «Photonic look» для слитого кадра:
//  локальный тонмаппинг (сжатие крупномасштабного контраста + сохранение деталей) → мягкое плечо светов
//  → подъём теней → Oklab: защита/утепление скинтонов, vibrance → sRGB → дизеринг.
//  Вывод — кроп uCrop в RGBA8 (строка 0 = верх кадра).
// =====================================================================================================
precision highp float;

uniform sampler2D uAcc;            // Σ(rgb·w), Σw — линейный слитый кадр
uniform sampler2D uLogLum;         // log2-яркость 1/8 с mipmap
uniform vec2  uSrcSize;
uniform vec4  uCrop;               // x, y, w, h (px исходного кадра)
uniform float uCompress;           // 0.6..0.9 — сжатие крупного контраста (меньше — сильнее HDR)
uniform float uDetail;             // 1.0..1.3 — локальные детали / микроконтраст
uniform float uExposureBoost;      // EV (ночь: +0.3..0.5)
uniform float uHighlightRolloff;   // 0..1
uniform float uShadowLift;         // 0..0.6
uniform float uVibrance;           // 0..0.5
uniform float uSkinWarmth;         // 0..1
uniform float uChromaDenoise;      // 0..1
uniform float uSeed;

out vec4 fragColor;

const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
const mat3 RGB_TO_LMS = mat3(
    0.4122214708, 0.2119034982, 0.0883024619,
    0.5363325363, 0.6806995451, 0.2817188376,
    0.0514459929, 0.1073969566, 0.6299787005);
const mat3 LMS_TO_LAB = mat3(
    0.2104542553,  1.9779984951,  0.0259040371,
    0.7936177850, -2.4285922050,  0.7827717662,
   -0.0040720468,  0.4505937099, -0.8086757660);
const mat3 LAB_TO_LMS = mat3(
    1.0,           1.0,           1.0,
    0.3963377774, -0.1055613458, -0.0894841775,
    0.2158037573, -0.0638541728, -1.2914855480);
const mat3 LMS_TO_RGB = mat3(
     4.0767416621, -1.2684380046, -0.0041960863,
    -3.3077115913,  2.6097574011, -0.7034186147,
     0.2309699292, -0.3413193965,  1.7076147010);

float lum(vec3 c) { return dot(c, LUMA); }

vec3 accColor(vec2 px) {
    vec4 a = texture(uAcc, px / uSrcSize);
    return max(a.rgb / max(a.a, 1e-4), 0.0);
}

vec3 linearToSrgb(vec3 l) {
    l = clamp(l, 0.0, 1.0);
    return mix(l * 12.92, 1.055 * pow(l, vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), l));
}

vec3 linearToOklab(vec3 c) {
    vec3 lms = RGB_TO_LMS * c;
    lms = sign(lms) * pow(abs(lms), vec3(1.0 / 3.0));
    return LMS_TO_LAB * lms;
}
vec3 oklabToLinear(vec3 lab) {
    vec3 lms = LAB_TO_LMS * lab;
    return LMS_TO_RGB * (lms * lms * lms);
}

float skinMask(vec3 lab) {
    float chroma = length(lab.yz);
    float hueDeg = degrees(atan(lab.z, lab.y));
    float dh = abs(hueDeg - 50.0);
    float hueW = exp(-(dh * dh) / (2.0 * 15.0 * 15.0));
    float chromaW = smoothstep(0.015, 0.035, chroma) * (1.0 - smoothstep(0.14, 0.20, chroma));
    float lightW = smoothstep(0.18, 0.32, lab.x) * (1.0 - smoothstep(0.90, 0.97, lab.x));
    return hueW * chromaW * lightW;
}

// Мягкое плечо: наклон 1 в колене, асимптота 1.0
float shoulder(float l, float knee) {
    if (l <= knee) return l;
    float r = 1.0 - knee;
    return knee + r * (1.0 - exp(-(l - knee) / r));
}

vec3 gamutCompressHigh(vec3 c) {
    float l = clamp(lum(c), 0.0, 1.0);
    float mx = max(c.r, max(c.g, c.b));
    if (mx > 1.0) c = mix(vec3(l), c, (1.0 - l) / max(mx - l, 1e-5));
    return clamp(c, 0.0, 1.0);
}

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

void main() {
    vec2 p = uCrop.xy + gl_FragCoord.xy;
    vec3 c = accColor(p);

    // 1. Хрома-шумоподавление: яркость из центра, цвет — из окрестности
    if (uChromaDenoise > 0.0) {
        vec3 s = c + accColor(p + vec2(2.0, 0.0)) + accColor(p - vec2(2.0, 0.0))
                   + accColor(p + vec2(0.0, 2.0)) + accColor(p - vec2(0.0, 2.0));
        s *= 0.2;
        float lc = lum(c);
        float ls = max(lum(s), 1e-6);
        c = mix(c, s * (lc / ls), uChromaDenoise);
    }

    // 2. Локальный тонмаппинг в log2-яркости
    float L = max(lum(c), 1e-6);
    float logL = log2(L);
    vec2 uv = p / uSrcSize;
    float base = 0.5 * (textureLod(uLogLum, uv, 1.5).r + textureLod(uLogLum, uv, 3.5).r);
    float key = textureLod(uLogLum, vec2(0.5), 16.0).r;
    // Света сжимаются сильнее теней: небо и лампы уходят ниже плеча и сохраняют цвет
    float hiK = mix(1.0, 0.72, smoothstep(0.5, 4.0, base - key));
    float baseOut = key + (base - key) * uCompress * hiK;
    float outLog = baseOut + (logL - base) * uDetail + uExposureBoost;
    c *= exp2(outLog - logL);

    // 3. Мягкое плечо светов (с сохранением оттенка) + сжатие гамута
    float knee = mix(0.85, 0.55, uHighlightRolloff);
    float L2 = max(lum(c), 1e-6);
    c *= shoulder(L2, knee) / L2;
    c = gamutCompressHigh(c);

    // 4. Тени без «молочного» чёрного
    float L3 = max(lum(c), 1e-6);
    float gate = smoothstep(0.0015, 0.012, L3);
    c *= (1.0 + uShadowLift * gate * pow(1.0 - clamp(L3, 0.0, 1.0), 6.0));

    // 5. Oklab: кожа и vibrance
    vec3 lab = linearToOklab(c);
    float skin = skinMask(lab);
    float chroma = length(lab.yz);
    float hue = atan(lab.z, lab.y);
    hue += (radians(52.0) - hue) * 0.30 * skin;
    chroma = mix(chroma, min(chroma * (1.0 + 0.04 * uSkinWarmth * skin), 0.13), skin);
    lab.yz = chroma * vec2(cos(hue), sin(hue));
    lab.z += 0.006 * uSkinWarmth * skin;
    lab.y += 0.002 * uSkinWarmth * skin;
    lab.x += 0.012 * skin * (1.0 - lab.x);
    float c2 = length(lab.yz);
    lab.yz *= 1.0 + uVibrance * (1.0 - smoothstep(0.0, 0.22, c2)) * (1.0 - skin);
    c = gamutCompressHigh(max(oklabToLinear(lab), 0.0));

    // 6. sRGB + треугольный дизеринг
    vec3 enc = linearToSrgb(c);
    float r1 = hash12(gl_FragCoord.xy + uSeed);
    float r2 = hash12(gl_FragCoord.xy + uSeed + 113.7);
    enc += vec3((r1 + r2 - 1.0) / 255.0);
    fragColor = vec4(clamp(enc, 0.0, 1.0), 1.0);
}
