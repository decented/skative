#version 100
// FISHEYE (§37a.3): barrel distortion with a soft vignette, the VX1000 and MK1 lens look.
// Each output pixel samples the frame nearer the centre the closer it is to the centre, so the
// middle bulges and straight lines bow out. The scale is normalised so a corner samples the
// frame's own corner: the edges are cropped to fill and no black corners appear.
// LookPreview.kt does the same maths on the CPU for the Finish step's still.
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
// The frame's width over its height.
uniform float uAspect;
uniform float uK1;
uniform float uK2;
// How dark the corners go, 0 to 1.
uniform float uVignette;
varying vec2 vTexSamplingCoord;

void main() {
  vec2 centred = vTexSamplingCoord - 0.5;
  // The radius in a frame whose half-diagonal is 1, measured square (aspect applied).
  float halfDiagonal = 0.5 * sqrt(uAspect * uAspect + 1.0);
  float r = length(centred * vec2(uAspect, 1.0)) / halfDiagonal;
  float r2 = r * r;
  float scale = (1.0 + uK1 * r2 + uK2 * r2 * r2) / (1.0 + uK1 + uK2);
  vec4 colour = texture2D(uTexSampler, 0.5 + centred * scale);
  float vignette = 1.0 - uVignette * smoothstep(0.45, 1.05, r);
  gl_FragColor = vec4(colour.rgb * vignette, 1.0);
}
