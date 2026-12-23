#version 300 es
// Полноэкранный квад; шейдеры фото работают в пиксельных координатах через gl_FragCoord.
in vec2 aPosition;
void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
}
