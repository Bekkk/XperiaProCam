#version 300 es
// =====================================================================================================
//  iphone_look_shader.frag — real-time «Photonic look» для превью и видеозаписи (OpenGL ES 3.2, Adreno 740)
//
//  Вход:  кадр Camera2 через SurfaceTexture (GL_TEXTURE_EXTERNAL_OES)
//         • SDR: 8-bit, BT.709 primaries, BT.709 OETF
//         • HLG10: 10-bit P010, BT.2020 primaries, HLG OETF (DynamicRangeProfiles.HLG10)
//  Выход: чистый SDR Rec.709 (BT.709 primaries + BT.709 OETF) → EGLSurface превью и вход MediaCodec (AVC).
//
//  Конвейер: decode → линеаризация (HLG OOTF / inverse BT.709) → BT.2020→BT.709 + gamut compress
//            → баланс белого → экспозиция → tone mapping (ACES-fit, гибрид hue-preserving/per-channel)
//            → подъём теней без «молочного» чёрного → Oklab: защита и утепление скинтонов, vibrance,
//            деликатный микроконтраст с шумовым порогом → BT.709 OETF → треугольный дизеринг (анти-бандинг).
//
//  Режимы сборки (GlShaderLoader вставляет строку сразу после #version):
//    #define USE_YUV_TARGET 1   — если есть GL_EXT_YUV_target: сырые Y'CbCr, свою матрицу считаем сами
//                                 (детерминированно для HLG/P010; рекомендуется на Snapdragon 8 Gen 2).
//    без define               — samplerExternalOES: YUV→RGB делает драйвер (R'G'B' в нелинейном виде).
// =====================================================================================================

#ifdef USE_YUV_TARGET
#extension GL_EXT_YUV_target : require
#else
#extension GL_OES_EGL_image_external_essl3 : require
#endif

precision highp float;
precision highp int;

in vec2 vTexCoord;           // уже умножено на SurfaceTexture.getTransformMatrix() и кроп формата кадра
out vec4 fragColor;

#ifdef USE_YUV_TARGET
uniform __samplerExternal2DY2YEXT uCameraTex;
#else
uniform samplerExternalOES uCameraTex;
#endif

uniform int   uInputTransfer;     // 0 = SDR BT.709, 1 = HLG BT.2020 (из ControllerState.Running.transfer)
uniform vec2  uTexelSize;         // 1 / размер входного буфера (glBufferSize)
uniform float uExposureEv;        // тонкая EV-подстройка в шейдере, по умолчанию 0.0
uniform float uTemperature;       // -1..+1 : холоднее … теплее (свайп-ползунок WB), 0.0
uniform float uTint;              // -1..+1 : зелёный … маджента, 0.0
uniform float uHdrWhiteScale;     // HLG: 1000 / 203 ≈ 4.926 (HDR reference white → 1.0)
uniform float uToneExposure;      // предэкспозиция перед ACES, ≈ 0.82 (ref white → ~0.75 линейного дисплея)
uniform float uHighlightRolloff;  // 0..1 : мягкость плеча в светах, 0.7
uniform float uShadowLift;        // 0..0.6 : подъём теней (чёрная точка сохраняется), 0.25
uniform float uMicroContrast;     // 0..1 : локальный контраст, 0.35 (без перешарпа)
uniform float uVibrance;          // 0..0.6 : насыщенность «не-кожи», 0.18
uniform float uSkinWarmth;        // 0..1 : тёплый сдвиг скинтонов, 0.5
uniform float uFrameIndex;        // счётчик кадров — для временного дизеринга

// ---------------------------------------------------------------------------------------------------
//  Константы
// ---------------------------------------------------------------------------------------------------
const vec3 LUMA_709  = vec3(0.2126, 0.7152, 0.0722);
const vec3 LUMA_2020 = vec3(0.2627, 0.6780, 0.0593);

// BT.2020 → BT.709 (линейный свет, D65). GLSL mat3 задаётся по столбцам.
const mat3 BT2020_TO_BT709 = mat3(
     1.6605, -0.1246, -0.0182,
    -0.5876,  1.1329, -0.1006,
    -0.0728, -0.0083,  1.1187);

// Oklab (Björn Ottosson), линейный BT.709/sRGB → LMS → Lab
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

// ---------------------------------------------------------------------------------------------------
//  Передаточные функции
// ---------------------------------------------------------------------------------------------------
vec3 bt709InverseOetf(vec3 v) {
    vec3 lo = v / 4.5;
    vec3 hi = pow((v + 0.099) / 1.099, vec3(1.0 / 0.45));
    return mix(lo, hi, step(vec3(0.081), v));
}

vec3 bt709Oetf(vec3 l) {
    l = clamp(l, 0.0, 1.0);
    vec3 lo = l * 4.5;
    vec3 hi = 1.099 * pow(l, vec3(0.45)) - 0.099;
    return mix(lo, hi, step(vec3(0.018), l));
}

// HLG inverse OETF (BT.2100) → сцена-линейный свет 0..1
vec3 hlgInverseOetf(vec3 e) {
    const float a = 0.17883277;
    const float b = 0.28466892;
    const float c = 0.55991073;
    vec3 lo = (e * e) / 3.0;
    vec3 hi = (exp((e - c) / a) + b) / 12.0;
    return mix(lo, hi, step(vec3(0.5), e));
}

// HLG OOTF для 1000-нитного эталонного дисплея (γ = 1.2) → дисплей-линейный, 1.0 = 1000 нит
vec3 hlgOotf(vec3 sceneLinear) {
    float ys = max(dot(sceneLinear, LUMA_2020), 1e-6);
    return sceneLinear * pow(ys, 0.2);
}

// ---------------------------------------------------------------------------------------------------
//  Чтение кадра
// ---------------------------------------------------------------------------------------------------
#ifdef USE_YUV_TARGET
// Сырые Y'CbCr из P010 (10 бит в старших разрядах 16-бит контейнера) или NV12 (8 бит), limited range.
vec3 yuvToRgbPrime(vec3 yuv, bool bt2020) {
    float yBlack = bt2020 ? 64.0 / 1023.98 : 16.0 / 255.0;
    float yScale = bt2020 ? 1023.98 / 876.0 : 255.0 / 219.0;
    float cMid   = bt2020 ? 512.0 / 1023.98 : 128.0 / 255.0;
    float cScale = bt2020 ? 1023.98 / 896.0 : 255.0 / 224.0;
    float y  = (yuv.x - yBlack) * yScale;
    float cb = (yuv.y - cMid) * cScale;
    float cr = (yuv.z - cMid) * cScale;
    vec3 rgb = bt2020
        ? vec3(y + 1.4746 * cr, y - 0.16455 * cb - 0.57135 * cr, y + 1.8814 * cb)   // BT.2020 NCL
        : vec3(y + 1.5748 * cr, y - 0.1873 * cb - 0.4681 * cr,  y + 1.8556 * cb);   // BT.709
    return clamp(rgb, 0.0, 1.0);
}
vec3 fetchPrime(vec2 uv) {
    return yuvToRgbPrime(texture(uCameraTex, uv).xyz, uInputTransfer == 1);
}
float fetchLumaPrime(vec2 uv) {
    // Y' уже есть в канале x — дёшево для микроконтраста
    float yBlack = (uInputTransfer == 1) ? 64.0 / 1023.98 : 16.0 / 255.0;
    float yScale = (uInputTransfer == 1) ? 1023.98 / 876.0 : 255.0 / 219.0;
    return clamp((texture(uCameraTex, uv).x - yBlack) * yScale, 0.0, 1.0);
}
#else
vec3 fetchPrime(vec2 uv) {
    return texture(uCameraTex, uv).rgb;
}
float fetchLumaPrime(vec2 uv) {
    return dot(texture(uCameraTex, uv).rgb, (uInputTransfer == 1) ? LUMA_2020 : LUMA_709);
}
#endif

// Нелинейный вход → линейный BT.709, где 1.0 = SDR reference white
vec3 decodeToLinear709(vec3 prime) {
    if (uInputTransfer == 1) {
        vec3 display2020 = hlgOotf(hlgInverseOetf(prime)) * uHdrWhiteScale;
        return BT2020_TO_BT709 * display2020;
    }
    return bt709InverseOetf(prime);
}

// ---------------------------------------------------------------------------------------------------
//  Гамут и баланс белого
// ---------------------------------------------------------------------------------------------------
// Мягкое сжатие внегамутных (отрицательных после BT.2020→709) цветов к оси яркости — без сдвига тона
vec3 gamutCompressNegative(vec3 c) {
    float l = dot(c, LUMA_709);
    float m = min(c.r, min(c.g, c.b));
    if (m < 0.0 && l > 0.0) {
        c = mix(vec3(l), c, l / (l - m));
    }
    return max(c, 0.0);
}

// Сжатие каналов > 1.0 к яркости (сохраняет оттенок неба/ламп вместо циана/жёлтого клиппинга)
vec3 gamutCompressHigh(vec3 c) {
    float l = clamp(dot(c, LUMA_709), 0.0, 1.0);
    float mx = max(c.r, max(c.g, c.b));
    if (mx > 1.0) {
        c = mix(vec3(l), c, (1.0 - l) / max(mx - l, 1e-5));
    }
    return clamp(c, 0.0, 1.0);
}

vec3 whiteBalance(vec3 c, float temperature, float tint) {
    vec3 gains = vec3(1.0 + 0.10 * temperature, 1.0 - 0.06 * tint, 1.0 - 0.10 * temperature);
    float lBefore = dot(c, LUMA_709);
    c *= gains;
    float lAfter = max(dot(c, LUMA_709), 1e-6);
    return c * (lBefore / lAfter);   // WB не меняет яркость — экспозицию держит AE
}

// ---------------------------------------------------------------------------------------------------
//  Tone mapping
// ---------------------------------------------------------------------------------------------------
// ACES filmic fit (Narkowicz) — плавное плечо, ненулевой наклон в светах
float acesCurve(float x) {
    x = max(x, 0.0);
    return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}
vec3 acesCurve3(vec3 x) {
    return vec3(acesCurve(x.r), acesCurve(x.g), acesCurve(x.b));
}

// HDR (HLG): в средних тонах — hue-preserving по яркости (естественная кожа/небо),
// в ярких светах — переход к per-channel (лампы мягко уходят в белый, а не в неон).
vec3 toneMapHdr(vec3 c) {
    vec3 x = c * uToneExposure;
    float l = max(dot(x, LUMA_709), 1e-6);
    vec3 huePreserving = x * (acesCurve(l) / l);
    vec3 perChannel = acesCurve3(x);
    float maxC = max(x.r, max(x.g, x.b));
    float w = smoothstep(0.8, 6.0, maxC) * uHighlightRolloff;
    return gamutCompressHigh(mix(huePreserving, perChannel, w));
}

// SDR: HAL уже сжал диапазон — только мягкое плечо над коленом, чтобы клиппинг не был «ступенькой»
vec3 toneMapSdr(vec3 c) {
    float l = max(dot(c, LUMA_709), 1e-6);
    const float knee = 0.72;
    float lc = l;
    if (l > knee) {
        float d = l - knee;
        lc = knee + d / (1.0 + d / (1.0 - knee));     // Reinhard-плечо, асимптота 1.0
    }
    float lt = mix(l, lc, uHighlightRolloff * 0.6);
    return gamutCompressHigh(c * (lt / l));
}

// Подъём теней: g(L) = L·(1 + s·(1 − L)^6). При L→0 чёрное остаётся чёрным, пик подъёма ≈ L 0.12–0.15.
vec3 liftShadows(vec3 c, float s) {
    float l = max(dot(c, LUMA_709), 1e-6);
    float noiseGate = smoothstep(0.0015, 0.012, l);   // не тянем шум из глубокого чёрного
    float lt = l * (1.0 + s * noiseGate * pow(1.0 - clamp(l, 0.0, 1.0), 6.0));
    return c * (lt / l);
}

// ---------------------------------------------------------------------------------------------------
//  Oklab
// ---------------------------------------------------------------------------------------------------
vec3 linearToOklab(vec3 c) {
    vec3 lms = RGB_TO_LMS * c;
    lms = sign(lms) * pow(abs(lms), vec3(1.0 / 3.0));
    return LMS_TO_LAB * lms;
}
vec3 oklabToLinear(vec3 lab) {
    vec3 lms = LAB_TO_LMS * lab;
    return LMS_TO_RGB * (lms * lms * lms);
}

// Маска кожи в Oklab: оттенок ≈ 35–65° (центр 50°), умеренная хрома, средняя светлота.
// Работает для разных фототипов: тон кожи у всех людей лежит в узком секторе hue, отличается L и C.
float skinMask(vec3 lab) {
    float chroma = length(lab.yz);
    float hueDeg = degrees(atan(lab.z, lab.y));
    float dh = abs(hueDeg - 50.0);
    float hueW = exp(-(dh * dh) / (2.0 * 15.0 * 15.0));
    float chromaW = smoothstep(0.015, 0.035, chroma) * (1.0 - smoothstep(0.14, 0.20, chroma));
    float lightW = smoothstep(0.18, 0.32, lab.x) * (1.0 - smoothstep(0.90, 0.97, lab.x));
    return hueW * chromaW * lightW;
}

// ---------------------------------------------------------------------------------------------------
//  Дизеринг: треугольный шум ±1 LSB (8-bit) — убирает бандинг неба после сжатия Instagram/TikTok
// ---------------------------------------------------------------------------------------------------
float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}
vec3 triangularDither(vec2 fragCoord, float frame) {
    vec2 seed = fragCoord + vec2(mod(frame, 64.0) * 17.0, mod(frame, 64.0) * 29.0);
    float r1 = hash12(seed);
    float r2 = hash12(seed + 113.7);
    return vec3((r1 + r2 - 1.0) / 255.0);
}

// ===================================================================================================
void main() {
    // ---- 1. Декодирование и линеаризация ----
    vec3 prime = fetchPrime(vTexCoord);
    vec3 lin = decodeToLinear709(prime);
    lin = gamutCompressNegative(lin);

    // ---- 2. Баланс белого и экспозиция ----
    lin = whiteBalance(lin, uTemperature, uTint);
    lin *= exp2(uExposureEv);

    // ---- 3. Tone mapping: мягкие света, детальные тени ----
    vec3 disp = (uInputTransfer == 1) ? toneMapHdr(lin) : toneMapSdr(lin);
    disp = liftShadows(disp, uShadowLift);

    // ---- 4. Цвет в Oklab: кожа, vibrance ----
    vec3 lab = linearToOklab(disp);
    float skin = skinMask(lab);

    // 4a. Скинтоны: сводим оттенок к тёплому центру (убирает зелень/красноту от смешанного света),
    //     лёгкое утепление и мягкий подъём светлоты; насыщенность кожи не бустим.
    float chroma = length(lab.yz);
    float hue = atan(lab.z, lab.y);
    float targetHue = radians(52.0);   // чуть теплее среднего тона кожи (≈50°)
    float hueShift = (targetHue - hue) * 0.30 * skin;
    hue += hueShift;
    float skinChroma = min(chroma * (1.0 + 0.04 * uSkinWarmth * skin), 0.13);
    chroma = mix(chroma, skinChroma, skin);
    lab.yz = chroma * vec2(cos(hue), sin(hue));
    lab.z += 0.006 * uSkinWarmth * skin;      // +жёлтый
    lab.y += 0.002 * uSkinWarmth * skin;      // +чуть красного
    lab.x += 0.012 * skin * (1.0 - lab.x);    // «свечение» кожи без пересвета

    // 4b. Vibrance для всего, кроме кожи: сильнее для ненасыщенных цветов, слабее для уже ярких
    float c2 = length(lab.yz);
    float vib = 1.0 + uVibrance * (1.0 - smoothstep(0.0, 0.22, c2)) * (1.0 - skin);
    lab.yz *= vib;

    // ---- 5. Микроконтраст: 4 тапа на радиусе 2 texel, шумовой порог, ограничение ореолов ----
    vec2 r = uTexelSize * 2.0;
    float yc = fetchLumaPrime(vTexCoord);
    float ya = fetchLumaPrime(vTexCoord + vec2( r.x, 0.0));
    float yb = fetchLumaPrime(vTexCoord + vec2(-r.x, 0.0));
    float yd = fetchLumaPrime(vTexCoord + vec2(0.0,  r.y));
    float ye = fetchLumaPrime(vTexCoord + vec2(0.0, -r.y));
    float localMean = (ya + yb + yd + ye + yc * 4.0) * 0.125;
    float detail = yc - localMean;
    float noiseGate = smoothstep(0.003, 0.012, abs(detail));          // не усиливаем шум на гладких участках
    float midtones = smoothstep(0.04, 0.25, lab.x) * (1.0 - smoothstep(0.80, 0.97, lab.x));
    float mc = uMicroContrast * (1.0 - 0.65 * skin);                    // кожа остаётся мягкой
    lab.x += clamp(detail, -0.035, 0.035) * mc * noiseGate * midtones * 1.6;

    // ---- 6. Обратно в линейный BT.709 → Rec.709 OETF → дизеринг ----
    vec3 outLin = gamutCompressHigh(gamutCompressNegative(oklabToLinear(lab)));
    vec3 encoded = bt709Oetf(outLin);
    encoded += triangularDither(gl_FragCoord.xy, uFrameIndex);

    fragColor = vec4(clamp(encoded, 0.0, 1.0), 1.0);
}
