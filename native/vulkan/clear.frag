#version 450
layout(push_constant) uniform Clear { vec4 color; } value;
layout(location=0) out vec4 outputColor;
void main() {
    outputColor = value.color;
}
