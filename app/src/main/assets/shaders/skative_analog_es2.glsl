#version 100
// ANALOG (§37a.3): one pass of tape. Slight softening, chroma bleed (the U and V channels
// smeared to the right, as a camcorder's colour lags its brightness), light grain that moves
// with the frame, and faint scanlines. The 4:3 crop is the Presentation before it; the date
// stamp is an overlay after it. LookPreview.kt does the same maths on the CPU.
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
// One pixel across and one down, in texture coordinates.
uniform vec2 uTexelSize;
// Seconds into the item, wrapped, so the grain moves.
uniform float uTime;
// Scanlines across the frame's height.
uniform float uLines;
varying vec2 vTexSamplingCoord;

float hash(vec2 p) {
  return fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453);
}

vec3 toYuv(vec3 c) {
  float y = dot(c, vec3(0.299, 0.587, 0.114));
  return vec3(y, (c.b - y) * 0.565, (c.r - y) * 0.713);
}

vec3 toRgb(vec3 yuv) {
  return vec3(
      yuv.x + 1.403 * yuv.z,
      yuv.x - 0.344 * yuv.y - 0.714 * yuv.z,
      yuv.x + 1.770 * yuv.y);
}

vec3 sampleAt(vec2 at) {
  return texture2D(uTexSampler, at).rgb;
}

void main() {
  vec2 uv = vTexSamplingCoord;
  vec2 dx = vec2(uTexelSize.x, 0.0);
  vec2 dy = vec2(0.0, uTexelSize.y);

  vec3 soft = sampleAt(uv) * 0.4
      + (sampleAt(uv + dx * 1.5) + sampleAt(uv - dx * 1.5)) * 0.2
      + (sampleAt(uv + dy) + sampleAt(uv - dy)) * 0.1;
  vec3 yuv = toYuv(soft);

  vec3 bleedNear = toYuv(sampleAt(uv - dx * 4.0));
  vec3 bleedFar = toYuv(sampleAt(uv - dx * 8.0));
  yuv.yz = (yuv.yz * 0.4 + bleedNear.yz * 0.35 + bleedFar.yz * 0.25) * 0.85;

  float grain = hash(floor(uv / uTexelSize) + vec2(uTime * 61.0, uTime * 17.0)) - 0.5;
  yuv.x += grain * 0.06;

  float line = 0.5 + 0.5 * cos(uv.y * uLines * 6.2831853);
  yuv.x *= 1.0 - 0.07 * line;

  vec3 rgb = clamp(toRgb(yuv), 0.0, 1.0);
  gl_FragColor = vec4(rgb * 0.94 + 0.03, 1.0);
}
