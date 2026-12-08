package dev.whalestorm.nhupscale.bridge;

/** Shader helpers shared with the bridge package (they live in RenderScale). */
public final class ShaderUtil {

    private ShaderUtil() {}

    public static String load(String name) throws Exception {
        return dev.whalestorm.nhupscale.RenderScale.shaderSource(name);
    }

    public static int compile(int type, String src) {
        return dev.whalestorm.nhupscale.RenderScale.compileShader(type, src);
    }

    public static int link(int vert, int frag) {
        return dev.whalestorm.nhupscale.RenderScale.linkProgram(vert, frag);
    }
}
