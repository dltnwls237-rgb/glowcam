#version 300 es
// GlowCam beauty shader.
// All coordinates are "upright image space": uv (0,0) = top-left of the photo,
// landmark uniforms are in pixels of that same image.
//
// Pipeline per output pixel:
//   1. Geometric warp (slim jaw, enlarge eyes) -> blended by the PERSON mask so
//      background pixels are never moved (straight lines behind you stay straight).
//   2. Edge-preserving skin smoothing + brightening, limited to a FACE mask
//      (feathered face-oval polygon minus eyes / brows / lips, weighted by skin colour).
//   3. Optional colour filter.
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uTex;
uniform sampler2D uSeg;
uniform vec2 uSize;
uniform int uHasFace;
uniform int uHasSeg;
uniform int uBypass;

uniform vec2 uOval[36];
uniform vec4 uEyes[2];     // xy = centre, z = warp radius
uniform vec4 uEyeMask[2];  // xy = centre, zw = ellipse radii
uniform vec4 uBrow[2];
uniform vec4 uLip;
uniform vec4 uSlim[6];     // xy = control point, zw = displacement at full strength
uniform float uSlimR;
uniform float uFeather;
uniform float uSmoothR;

uniform float uSmooth;
uniform float uWhiten;
uniform float uSlimAmt;
uniform float uEyeAmt;
uniform int uFilter;

float personAt(vec2 uv) {
    if (uHasSeg == 0) return 1.0;
    return smoothstep(0.25, 0.75, texture(uSeg, uv).r);
}

vec2 warp(vec2 p) {
    vec2 d = vec2(0.0);
    float r2 = uSlimR * uSlimR;
    for (int i = 0; i < 6; i++) {
        vec2 v = p - uSlim[i].xy;
        float dd = dot(v, v);
        if (dd < r2) {
            float w = 1.0 - dd / r2;
            d -= uSlim[i].zw * uSlimAmt * w * w;
        }
    }
    vec2 q = p + d;
    for (int i = 0; i < 2; i++) {
        vec2 v = q - uEyes[i].xy;
        float r = uEyes[i].z;
        float dist = length(v);
        if (dist < r) {
            float t = dist / r;
            q = uEyes[i].xy + v * (1.0 - uEyeAmt * 0.28 * (1.0 - t * t));
        }
    }
    return q;
}

float ovalMask(vec2 p) {
    bool inside = false;
    float md = 1e9;
    int j = 35;
    for (int i = 0; i < 36; i++) {
        vec2 a = uOval[i];
        vec2 b = uOval[j];
        if (((a.y > p.y) != (b.y > p.y)) &&
            (p.x < (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x)) {
            inside = !inside;
        }
        vec2 pa = p - a;
        vec2 ba = b - a;
        float h = clamp(dot(pa, ba) / dot(ba, ba), 0.0, 1.0);
        md = min(md, length(pa - ba * h));
        j = i;
    }
    float sd = inside ? md : -md;
    return smoothstep(-uFeather * 0.15, uFeather, sd);
}

float ellipse(vec2 p, vec4 e) {
    vec2 v = (p - e.xy) / e.zw;
    return 1.0 - smoothstep(0.75, 1.15, length(v));
}

float skinLikelihood(vec3 c) {
    float y = dot(c, vec3(0.299, 0.587, 0.114));
    float cb = (c.b - y) * 0.564 + 0.5;
    float cr = (c.r - y) * 0.713 + 0.5;
    return smoothstep(0.22, 0.32, cb) * (1.0 - smoothstep(0.52, 0.58, cb)) *
           smoothstep(0.49, 0.53, cr) * (1.0 - smoothstep(0.70, 0.76, cr));
}

vec3 bilateral(vec2 uv, float lod) {
    vec2 px = 1.0 / uSize;
    vec3 c0 = textureLod(uTex, uv, lod).rgb;
    vec3 sum = c0;
    float wsum = 1.0;
    for (int ring = 1; ring <= 3; ring++) {
        float fr = float(ring);
        float rr = uSmoothR * fr / 3.0;
        float ws = exp(-fr * fr / 5.0);
        float off = (ring == 2) ? 0.5 : 0.0;
        for (int k = 0; k < 8; k++) {
            float a = (float(k) + off) * 0.7853982;
            vec2 o = vec2(cos(a), sin(a)) * rr * px;
            vec3 c = textureLod(uTex, uv + o, lod).rgb;
            vec3 dc = c - c0;
            float w = ws * exp(-dot(dc, dc) / 0.018);
            sum += c * w;
            wsum += w;
        }
    }
    return sum / wsum;
}

vec3 applyFilter(vec3 c, int f) {
    float y = dot(c, vec3(0.299, 0.587, 0.114));
    if (f == 1) {        // milky
        c = pow(mix(c, vec3(1.0), 0.06), vec3(0.88));
        c = mix(vec3(dot(c, vec3(0.299, 0.587, 0.114))), c, 0.92);
    } else if (f == 2) { // warm
        c = pow(c * vec3(1.06, 1.0, 0.9), vec3(0.95));
    } else if (f == 3) { // cool
        c = c * vec3(0.93, 1.0, 1.07);
    } else if (f == 4) { // pink
        c = c * vec3(1.07, 0.96, 1.03) + vec3(0.03, 0.0, 0.02);
    } else if (f == 5) { // mono
        c = vec3(smoothstep(0.02, 0.98, y));
    } else if (f == 6) { // film
        c = c * 0.86 + 0.07;
        c *= vec3(1.03, 1.0, 0.93);
        c = mix(vec3(dot(c, vec3(0.299, 0.587, 0.114))), c, 0.8);
    }
    return clamp(c, 0.0, 1.0);
}

void main() {
    vec2 uv = vUv;
    if (uBypass == 1) {
        fragColor = vec4(texture(uTex, uv).rgb, 1.0);
        return;
    }
    vec2 p = uv * uSize;
    vec2 srcUv = uv;
    float face = 0.0;

    if (uHasFace == 1) {
        vec2 q = warp(p);
        // Only the person is reshaped; background pixels keep their original position.
        q = p + (q - p) * personAt(uv);
        srcUv = q / uSize;

        face = ovalMask(q);
        if (face > 0.001) {
            face *= (1.0 - ellipse(q, uEyeMask[0])) * (1.0 - ellipse(q, uEyeMask[1]));
            face *= (1.0 - ellipse(q, uBrow[0])) * (1.0 - ellipse(q, uBrow[1]));
            face *= (1.0 - ellipse(q, uLip));
        }
    }

    vec3 c = texture(uTex, srcUv).rgb;

    if (face > 0.001) {
        face *= mix(0.3, 1.0, skinLikelihood(c));
        if (uSmooth > 0.0) {
            float lod = max(0.0, log2(uSmoothR / 8.0));
            vec3 blur = bilateral(srcUv, lod);
            c = mix(c, blur, clamp(uSmooth * face * 0.92, 0.0, 1.0));
        }
        if (uWhiten > 0.0) {
            float beta = 1.0 + 2.5 * uWhiten;
            vec3 bright = log(c * (beta - 1.0) + 1.0) / log(beta);
            bright += vec3(0.015, 0.0, 0.008) * uWhiten; // a touch of rosiness
            c = mix(c, bright, face);
        }
    }

    fragColor = vec4(applyFilter(clamp(c, 0.0, 1.0), uFilter), 1.0);
}
