#version 100
// The part editor's looks (§37a.3): a full-frame quad, sampling the frame the same way up.
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}
