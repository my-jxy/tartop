package com.wangzan101.mika.ui;

// Screen-edge glow: a direct port of DSH Go's EdgeBeam (AGPL-3.0, personal use;
// DSH Go by ccch1mneyyy, github.com/ccch1mneyyy/dsh-Go). The AGSL shader and the
// model constants/formulas are theirs, translated Kotlin -> Java as literally as
// possible. Portions of the original derive from Libraries.dev Border beam and
// Distortion waves (MIT, Copyright (c) 2026 Jakub Antalik).

import android.content.Context;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.os.SystemClock;
import android.view.RoundedCorner;
import android.view.View;
import android.view.WindowInsets;

public class GlowView extends View {
    // 光圈双样式（阶段五第 2 步，规格 glow-style-spec.md）：
    // CLASSIC = 现有 EdgeBeam 移植（行为不变）；EDGE = 沿边跑光
    // （蓝色 #5cc8ff、11 秒/圈、拖尾光晕、暂停停住变灰、30fps 上限）。
    public static final int STYLE_CLASSIC = 0;
    public static final int STYLE_EDGE = 1;
    private static final int EDGE_COLOR = 0xFF5CC8FF;
    private static final int EDGE_GREY = 0xFF9AA3AD;
    private static final double EDGE_LAP_S = 11.0;
    private static final float EDGE_SHARE = 0.13f;   // 光带占周长比例（规格 10%–16%）
    private static final float EDGE_LINE_DP = 3f;
    // 光晕（阶段五第 3 步小修）：不用 BlurMaskFilter。光圈窗为硬件加速 overlay
    // （IslandService 未设 layer type、清单未关硬件加速），BlurMaskFilter 每帧
    // 全屏模糊要走离屏渲染、各设备表现不一致；改宽描边低 alpha 三层叠画，
    // 纯 STROKE 绘制全程硬件加速。参数（线宽 dp / 基础 alpha，实际 alpha 再乘 fade）：
    // 外层 20dp/20、中层 13dp/36、内层 7dp/58，宽→窄依次画，核心 3dp 光带叠在其上。
    private static final float[] EDGE_HALO_WIDTHS_DP = {20f, 13f, 7f};
    private static final int[] EDGE_HALO_ALPHAS = {20, 36, 58};
    private static final int EDGE_SLICES = 28;       // 拖尾分段数（亮头→渐隐尾）
    private static final long EDGE_FRAME_MS = 33L;   // 30fps 上限

    // ---- EdgeBeamSpec ----
    private static final float WIDTH_DP = 14f;
    private static final float LINE_DP = 3f;
    private static final float CORE_DP = 2.5f;
    private static final float BLOOM_DP = 26f;
    private static final float UNEVEN = 0.3f;
    private static final float BEAM_SHARE = 0.2f;
    private static final float BEAM_GAIN = 0.35f;
    private static final float CORE_REST = 0.75f;
    private static final float BLOOM_REST = 0.6f;
    private static final float CORE_WHITEN = 0.5f;
    private static final double BEAM_LAP_S = 8.0;
    private static final double HUE_LAP_S = 24.0;
    private static final long FADE_IN_MS = 600L;
    private static final double CALM = 0.5;
    private static final float CORNER_FALLBACK_DP = 28f;
    // DARK preset
    private static final float P_RIM = 0.9f, P_LINE = 0.55f, P_CORE = 0.95f, P_BLOOM = 0.6f;
    // Seed: mist blue (DSH's default when no accent was ever written).
    private static final int SEED = 0xFF7C9FC4;

    private static final String AGSL = String.join("\n",
        "uniform float2 size;",
        "uniform float radius;",
        "uniform float width;",
        "uniform float line;",
        "uniform float core;",
        "uniform float2 bloom;",
        "uniform float bloomRest;",
        "uniform float uneven;",
        "uniform float maxThick;",
        "uniform float reach;",
        "uniform float4 peaks;",
        "uniform float gain;",
        "uniform float whiten;",
        "uniform float beamOn;",
        "uniform float sigma;",
        "uniform float perimeter;",
        "uniform float head;",
        "uniform float hue;",
        "uniform float still;",
        "uniform float4 lumps[7];",
        "uniform float4 palette[9];",
        "",
        "float perimeterAt(float2 p, float2 h, float r) {",
        "    float ex = max(h.x - r, 0.0);",
        "    float ey = max(h.y - r, 0.0);",
        "    float arc = 1.5707963 * r;",
        "    float ax = abs(p.x);",
        "    float ay = abs(p.y);",
        "    if (ax > ex && ay > ey) {",
        "        float2 v = p - float2(sign(p.x) * ex, sign(p.y) * ey);",
        "        float a = 0.0;",
        "        float base = 0.0;",
        "        if (p.x >= 0.0 && p.y < 0.0) { a = atan(v.x, -v.y); base = ex; }",
        "        else if (p.x >= 0.0) { a = atan(v.y, v.x); base = ex + arc + 2.0 * ey; }",
        "        else if (p.y >= 0.0) { a = atan(-v.x, v.y); base = 3.0 * ex + 2.0 * arc + 2.0 * ey; }",
        "        else { a = atan(-v.y, -v.x); base = 3.0 * ex + 3.0 * arc + 4.0 * ey; }",
        "        return base + r * clamp(a, 0.0, 1.5707963);",
        "    }",
        "    bool side = ax > ex ? true : (ay > ey ? false : (h.x - ax) < (h.y - ay));",
        "    if (side) {",
        "        return p.x >= 0.0 ? ex + arc + (p.y + ey) : 3.0 * ex + 3.0 * arc + 2.0 * ey + (ey - p.y);",
        "    }",
        "    return p.y < 0.0 ? (p.x >= 0.0 ? p.x : perimeter + p.x) : ex + 2.0 * arc + 2.0 * ey + (ex - p.x);",
        "}",
        "",
        "half4 main(float2 xy) {",
        "    float2 h = size * 0.5;",
        "    float2 p = xy - h;",
        "    float2 q = abs(p) - (h - radius);",
        "    float inset = max(-(length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius), 0.0);",
        "    if (inset > reach) return half4(0.0);",
        "    float s = perimeterAt(p, h, radius);",
        "    float t = 0.08;",
        "    for (int i = 0; i < 7; i++) {",
        "        float ds = s - lumps[i].x;",
        "        ds -= perimeter * floor(ds / perimeter + 0.5);",
        "        float k = ds / lumps[i].y;",
        "        t += lumps[i].z * exp(-k * k);",
        "    }",
        "    float beam = 0.0;",
        "    for (int b = 0; b < 2; b++) {",
        "        float ds = s - head - perimeter * 0.5 * float(b);",
        "        ds -= perimeter * floor(ds / perimeter + 0.5);",
        "        float k = ds / sigma;",
        "        beam += exp(-k * k);",
        "    }",
        "    beam = min(beam, 1.0) * beamOn * (1.0 - still);",
        "    float rimK = inset / (width * min(1.0 + uneven * (max(t / 1.0498, 0.04) - 1.0), maxThick));",
        "    float lineK = inset / line;",
        "    float coreK = inset / core;",
        "    float rimA = mix(exp(-rimK * rimK) * peaks.x * (1.0 + gain * beam) / (1.0 + gain), exp(-lineK * lineK) * peaks.y, still);",
        "    float coreA = exp(-coreK * coreK) * peaks.z * mix(peaks.w, 1.0, beam) * (1.0 - still);",
        "    float bloomK = inset / bloom.x;",
        "    rimA = (1.0 - (1.0 - rimA) * (1.0 - exp(-bloomK * bloomK) * bloom.y * mix(bloomRest, 1.0, beam) * (1.0 - still)))",
        "        * (1.0 - smoothstep(reach * 0.8, reach, inset));",
        "    float u = s / perimeter * 9.0 + hue;",
        "    u -= 9.0 * floor(u / 9.0);",
        "    float fu = floor(u);",
        "    int i0 = int(fu);",
        "    float m = u - fu;",
        "    m = m * m * (3.0 - 2.0 * m);",
        "    float4 c0 = palette[0];",
        "    float4 c1 = palette[0];",
        "    for (int j = 0; j < 9; j++) {",
        "        if (j == i0) c0 = palette[j];",
        "        if (j == i0 + 1) c1 = palette[j];",
        "    }",
        "    float3 rgb = mix(c0.rgb, c1.rgb, m);",
        "    float3 coreRgb = mix(rgb, float3(1.0), whiten * beam);",
        "    float a = coreA + rimA * (1.0 - coreA);",
        "    return half4(half3(coreRgb * coreA + rgb * rimA * (1.0 - coreA)), half(a));",
        "}");

    private final float density;
    private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bandPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path band = new Path();
    private final Path ring = new Path();
    private final Path core = new Path();
    private final float[] lumps = new float[7 * 4];
    private RuntimeShader shader;
    private boolean shaderOk = false;
    private float cornerPx = -1f;
    private float perimeter = 0f;
    private boolean running = false;
    private long startMs = 0L;
    private long lastMs = -1L;
    private double phase = 0.0;

    // 沿边跑光状态
    private int style = STYLE_CLASSIC;
    private boolean paused = false;
    private double edgePhase = 0.0;          // 0..1，一圈进度
    private final Path edgePath = new Path();
    private final PathMeasure edgeMeasure = new PathMeasure();
    private final Path slicePath = new Path();
    private final Path tailPath = new Path();   // segment() 跨 0 点时的尾段，成员复用免每帧分配
    private final Paint edgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float edgeLength = 0f;

    /** 切换光圈样式；切到沿边跑光时从头起跑，切回经典沿用其原有相位。 */
    public void setStyle(int s) {
        if (s == style) return;
        style = s;
        if (style == STYLE_EDGE) {
            edgePhase = 0.0;
            lastMs = -1L;
            if (getWidth() > 0 && getHeight() > 0 && cornerPx >= 0) buildEdge(getWidth(), getHeight());
        }
        invalidate();
    }

    public int getStyle() { return style; }

    /** 通道暂停语义（规格）：沿边跑光停住变灰，解除恢复跑动与蓝色；
     *  经典光圈维持现有暂停表现（不改）。 */
    public void setPaused(boolean p) {
        if (p == paused) return;
        paused = p;
        lastMs = -1L;   // 恢复时不把暂停时长计入相位
        invalidate();
    }

    public boolean isPaused() { return paused; }

    public GlowView(Context c) {
        super(c);
        density = c.getResources().getDisplayMetrics().density;
        bandPaint.setStyle(Paint.Style.STROKE);
        corePaint.setStyle(Paint.Style.STROKE);
        edgePaint.setStyle(Paint.Style.STROKE);
        edgePaint.setStrokeCap(Paint.Cap.ROUND);
        edgePaint.setStrokeWidth(EDGE_LINE_DP * density);
        haloPaint.setStyle(Paint.Style.STROKE);
        haloPaint.setStrokeCap(Paint.Cap.ROUND);
        // 线宽/alpha 在 drawEdge 里逐层设置（见 EDGE_HALO_* 常量），不挂 MaskFilter。
        try {
            shader = new RuntimeShader(AGSL);
            shaderOk = true;
        } catch (Exception e) {
            shaderOk = false;
        }
    }

    private float dp(float v) { return v * density; }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        running = true;
        startMs = SystemClock.uptimeMillis();
        lastMs = -1L;
        phase = 0.0;
        try {
            WindowInsets in = getRootWindowInsets();
            if (in != null) {
                int m = 0;
                for (int pos = 0; pos < 4; pos++) {
                    RoundedCorner rc = in.getRoundedCorner(pos);
                    if (rc != null) m = Math.max(m, rc.getRadius());
                }
                if (m > 0) cornerPx = m;
            }
        } catch (Exception ignored) {}
        if (cornerPx < 0) cornerPx = dp(CORNER_FALLBACK_DP);
        if (getWidth() > 0) {
            build(getWidth(), getHeight());
            buildEdge(getWidth(), getHeight());
        }
        invalidate();
    }

    @Override protected void onDetachedFromWindow() {
        running = false;
        super.onDetachedFromWindow();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        if (w > 0 && h > 0 && cornerPx >= 0) {
            build(w, h);
            buildEdge(w, h);
        }
    }

    /** 沿边跑光的周长路径：贴屏幕边缘圆角矩形，内收半个线宽使光带不被裁。 */
    private void buildEdge(int w, int h) {
        float inset = EDGE_LINE_DP * density / 2f + 1f;
        float r = Math.max(cornerPx - inset, 0f);
        edgePath.reset();
        edgePath.addRoundRect(new RectF(inset, inset, w - inset, h - inset), r, r, Path.Direction.CW);
        edgeMeasure.setPath(edgePath, false);
        edgeLength = edgeMeasure.getLength();
    }

    /** 沿边跑光一帧：亮头在前、拖尾渐隐，外加三层宽描边光晕；暂停时停住变灰。 */
    private void drawEdge(Canvas canvas, float fade) {
        if (edgeLength <= 0f) return;
        int color = paused ? EDGE_GREY : EDGE_COLOR;
        float head = (float) (edgePhase * edgeLength);
        float segLen = edgeLength * EDGE_SHARE;
        float slice = segLen / EDGE_SLICES;
        // 光晕层：整段光带三层宽描边叠画（宽→窄、低→高 alpha），替代 BlurMaskFilter
        slicePath.reset();
        if (segment(head - segLen, head, slicePath)) {
            haloPaint.setColor(color);
            for (int i = 0; i < EDGE_HALO_WIDTHS_DP.length; i++) {
                haloPaint.setStrokeWidth(EDGE_HALO_WIDTHS_DP[i] * density);
                haloPaint.setAlpha(Math.round(fade * EDGE_HALO_ALPHAS[i]));
                canvas.drawPath(slicePath, haloPaint);
            }
        }
        // 核心层：逐段渐隐（尾→头 alpha 递增），亮头略提白
        for (int i = 0; i < EDGE_SLICES; i++) {
            float end = head - slice * i;
            float start = end - slice;
            slicePath.reset();
            if (!segment(start, end, slicePath)) continue;
            float t = 1f - (float) i / EDGE_SLICES;          // 头 1 → 尾 ~0
            float a = t * t;
            int c = color;
            if (!paused && i == 0) c = mixWhite(color, 0.45f);
            edgePaint.setColor(c);
            edgePaint.setAlpha(Math.round(fade * a * 255));
            canvas.drawPath(slicePath, edgePaint);
        }
    }

    /** 取周长上 [start,end] 段（可跨 0 点环绕）；成功返回 true。 */
    private boolean segment(float start, float end, Path out) {
        float len = edgeLength;
        float s = start % len; if (s < 0) s += len;
        float e = end % len; if (e < 0) e += len;
        if (s <= e) {
            return edgeMeasure.getSegment(s, e, out, true);
        }
        boolean ok = edgeMeasure.getSegment(s, len, out, true);
        tailPath.reset();
        ok |= edgeMeasure.getSegment(0f, e, tailPath, true);
        out.addPath(tailPath);
        return ok;
    }

    private static int mixWhite(int argb, float f) {
        int r = (argb >> 16) & 0xFF, g = (argb >> 8) & 0xFF, b = argb & 0xFF;
        r += Math.round((255 - r) * f);
        g += Math.round((255 - g) * f);
        b += Math.round((255 - b) * f);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    // ---- EdgeRim ----
    private static double hash(double i, double a, double b) {
        double x = Math.sin(i * a + b) * 43758.5453;
        return x - Math.floor(x);
    }

    private static final double[] HA = new double[7];
    private static final double[] HB = new double[7];
    private static final double[] HC = new double[7];
    private static final float MAX_THICKNESS;
    static {
        double maxB = 0;
        for (int i = 0; i < 7; i++) {
            HA[i] = hash(i, 12.9898, 1.3);
            HB[i] = hash(i, 78.233, 4.1);
            HC[i] = hash(i, 39.425, 2.7);
            maxB = Math.max(maxB, (0.2 + 2.6 * HB[i]) * 1.25);
        }
        double raw = (maxB + 0.08) / 1.0498;
        MAX_THICKNESS = (float) (1.0 + UNEVEN * (raw - 1.0));
    }

    private static float perimeterOf(float w, float h, float r) {
        float ex = Math.max(w / 2 - r, 0f);
        float ey = Math.max(h / 2 - r, 0f);
        return (float) (4 * (ex + ey + 0.5 * Math.PI * r));
    }

    private void computeLumps(double time, float perim) {
        double t = time * CALM;
        double p = perim;
        for (int i = 0; i < 7; i++) {
            double fi = i;
            double centre = p * (fi + 0.35 * HA[i]) / 7 + t * (-22 + 44 * HB[i]) * density;
            double breath = 0.25 * Math.sin(t * (1.1 + 1.2 * HA[i]) + fi * 2.4);
            lumps[i * 4] = (float) (centre - p * Math.floor(centre / p));
            lumps[i * 4 + 1] = (float) (p / 7 * (0.2 + 0.25 * HC[i]));
            lumps[i * 4 + 2] = (float) ((0.2 + 2.6 * HB[i]) * (1 + breath));
            lumps[i * 4 + 3] = 0f;
        }
    }

    // ---- EdgeBeamPalette (Flutter HSL semantics, as in the original) ----
    private static float[] hslOf(int argb) {
        float r = ((argb >> 16) & 0xFF) / 255f;
        float g = ((argb >> 8) & 0xFF) / 255f;
        float b = (argb & 0xFF) / 255f;
        float max = Math.max(r, Math.max(g, b));
        float min = Math.min(r, Math.min(g, b));
        float delta = max - min;
        float hue;
        if (max == 0f || delta == 0f) hue = 0f;
        else if (max == r) hue = 60f * mod(mod((g - b) / delta, 6f), 6f);
        else if (max == g) hue = 60f * ((b - r) / delta + 2f);
        else hue = 60f * ((r - g) / delta + 4f);
        float l = (max + min) / 2f;
        float s = (l == 1f) ? 0f : clamp(delta / (1f - Math.abs(2f * l - 1f)), 0f, 1f);
        return new float[]{hue, s, l};
    }

    private static float mod(float x, float m) { return ((x % m) + m) % m; }
    private static float clamp(float v, float lo, float hi) { return Math.max(lo, Math.min(hi, v)); }

    private static int fromHsl(float hue, float s, float l) {
        float chroma = (1f - Math.abs(2f * l - 1f)) * s;
        float secondary = chroma * (1f - Math.abs(mod(hue / 60f, 2f) - 1f));
        float match = l - chroma / 2f;
        float r, g, b;
        if (hue < 60f) { r = chroma; g = secondary; b = 0f; }
        else if (hue < 120f) { r = secondary; g = chroma; b = 0f; }
        else if (hue < 180f) { r = 0f; g = chroma; b = secondary; }
        else if (hue < 240f) { r = 0f; g = secondary; b = chroma; }
        else if (hue < 300f) { r = secondary; g = 0f; b = chroma; }
        else { r = chroma; g = 0f; b = secondary; }
        return 0xFF000000 | (ch(r, match) << 16) | (ch(g, match) << 8) | ch(b, match);
    }

    private static int ch(float v, float match) {
        return Math.max(0, Math.min(255, Math.round((v + match) * 255f)));
    }

    private static int tone(float hue, float shift, float s, float l) {
        return fromHsl(mod(hue + shift, 360f), clamp(s, 0f, 1f), l);
    }

    private static int[] edgePalette(int seed) {
        float[] hsl = hslOf(seed);
        float hue = hsl[0];
        float sat = clamp(hsl[1] * 0.85f, 0.4f, 0.6f);
        int[] base = new int[]{
            tone(hue, 0f, sat, 0.62f),
            tone(hue, -24f, sat * 0.9f, 0.66f),
            tone(hue, 18f, sat, 0.6f),
            tone(hue, -10f, sat * 1.1f, 0.58f),
            tone(hue, 32f, sat * 0.85f, 0.66f),
            tone(hue, -36f, sat, 0.62f),
            tone(hue, 8f, sat * 0.9f, 0.7f),
            tone(hue, -16f, sat, 0.6f),
            tone(hue, 26f, sat, 0.64f),
        };
        int[] out = new int[9];
        for (int i = 0; i < 9; i++) {
            float[] h = hslOf(base[i]);
            out[i] = fromHsl(h[0], clamp(h[1] * 1.45f, 0.6f, 0.88f), 0.62f);
        }
        return out;
    }

    // ---- build (RimShader.look) ----
    private void build(int w, int h) {
        float r = cornerPx;
        perimeter = perimeterOf(w, h, r);
        int[] palette = edgePalette(SEED);
        if (shaderOk) {
            float widthPx = WIDTH_DP * density;
            float reach = Math.max(MAX_THICKNESS, BLOOM_DP / WIDTH_DP) * 2.55f * widthPx;
            RectF screen = new RectF(0, 0, w, h);
            band.reset();
            band.setFillType(Path.FillType.EVEN_ODD);
            band.addRoundRect(screen, r, r, Path.Direction.CW);
            band.addRect(new RectF(reach, reach, w - reach, h - reach), Path.Direction.CW);
            shader.setFloatUniform("size", (float) w, (float) h);
            shader.setFloatUniform("radius", r);
            shader.setFloatUniform("width", widthPx);
            shader.setFloatUniform("line", LINE_DP * density);
            shader.setFloatUniform("core", CORE_DP * density);
            shader.setFloatUniform("reach", reach);
            shader.setFloatUniform("peaks", P_RIM, P_LINE, P_CORE, CORE_REST);
            shader.setFloatUniform("bloom", BLOOM_DP * density, P_BLOOM);
            shader.setFloatUniform("bloomRest", BLOOM_REST);
            shader.setFloatUniform("uneven", UNEVEN);
            shader.setFloatUniform("maxThick", MAX_THICKNESS);
            shader.setFloatUniform("gain", BEAM_GAIN);
            shader.setFloatUniform("whiten", CORE_WHITEN);
            shader.setFloatUniform("beamOn", 1f);
            shader.setFloatUniform("sigma", perimeter * BEAM_SHARE);
            shader.setFloatUniform("perimeter", perimeter);
            float[] rgb = new float[palette.length * 4];
            for (int i = 0; i < palette.length; i++) {
                rgb[i * 4] = ((palette[i] >> 16) & 0xFF) / 255f;
                rgb[i * 4 + 1] = ((palette[i] >> 8) & 0xFF) / 255f;
                rgb[i * 4 + 2] = (palette[i] & 0xFF) / 255f;
                rgb[i * 4 + 3] = 1f;
            }
            shader.setFloatUniform("palette", rgb);
            rimPaint.setShader(shader);
        } else {
            // Their pre-13 fallback: blurred band + bright core, sweep palette.
            int[] colours = new int[palette.length + 1];
            for (int i = 0; i < colours.length; i++) colours[i] = palette[i % palette.length];
            Shader grad = new SweepGradient(w / 2f, h / 2f, colours, null);
            ring.reset();
            ring.addRoundRect(new RectF(0, 0, w, h), r, r, Path.Direction.CW);
            bandPaint.setStrokeWidth(2 * WIDTH_DP * density);
            bandPaint.setShader(grad);
            bandPaint.setMaskFilter(new BlurMaskFilter(WIDTH_DP * density, BlurMaskFilter.Blur.NORMAL));
            float corePx = CORE_DP * density;
            core.reset();
            core.addRoundRect(new RectF(corePx / 2, corePx / 2, w - corePx / 2, h - corePx / 2),
                r - corePx / 2, r - corePx / 2, Path.Direction.CW);
            corePaint.setStrokeWidth(corePx);
            corePaint.setShader(grad);
        }
    }

    // ---- per-frame (RimShader.frame + EdgeBeamClock) ----
    private static double cubicBezierEase(double x) {
        if (x <= 0) return 0.0;
        if (x >= 1) return 1.0;
        double lo = 0.0, hi = 1.0, t = x;
        for (int i = 0; i < 30; i++) {
            double mt = 1 - t;
            double bx = 3 * mt * mt * t * 0.25 + 3 * mt * t * t * 0.25 + t * t * t;
            if (bx < x) lo = t; else hi = t;
            t = (lo + hi) / 2;
        }
        double mt = 1 - t;
        return 3 * mt * mt * t * 0.1 + 3 * mt * t * t * 1.0 + t * t * t;
    }

    @Override protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        if (w == 0 || h == 0) return;
        long now = SystemClock.uptimeMillis();
        double dt = 0.0;
        if (lastMs >= 0) dt = Math.min(Math.max(now - lastMs, 0), 100) / 1000.0;
        lastMs = now;
        phase += dt;
        double p = Math.min((now - startMs) / (double) FADE_IN_MS, 1.0);
        float fade = (float) cubicBezierEase(p);

        if (style == STYLE_EDGE) {
            if (!paused) {
                edgePhase += dt / EDGE_LAP_S;
                edgePhase -= Math.floor(edgePhase);
            }
            drawEdge(canvas, fade);
            // 暂停时停住：画完灰帧不再排帧，setPaused(false) 会 invalidate 恢复
            if (running && !paused) postInvalidateDelayed(EDGE_FRAME_MS);
            return;
        }

        if (shaderOk) {
            computeLumps(phase, perimeter);
            shader.setFloatUniform("lumps", lumps);
            double lap = phase / BEAM_LAP_S;
            shader.setFloatUniform("head", (float) (perimeter * (lap - Math.floor(lap))));
            double hlap = phase / HUE_LAP_S;
            shader.setFloatUniform("hue", (float) (9 * (hlap - Math.floor(hlap))));
            shader.setFloatUniform("still", 0f);
            rimPaint.setAlpha(Math.round(fade * 255));
            canvas.drawPath(band, rimPaint);
        } else {
            bandPaint.setAlpha(Math.round(P_RIM / (1f + BEAM_GAIN) * fade * 255));
            canvas.drawPath(ring, bandPaint);
            corePaint.setAlpha(Math.round(P_CORE * CORE_REST * fade * 255));
            canvas.drawPath(core, corePaint);
        }

        if (running) postInvalidateDelayed(16);
    }
}
