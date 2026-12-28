package net.ranold.polychrome.gpu;

// an OpenGL buffer's id, GlBuffer itself is not public (MixinGlBuffer)
public interface GlHandle {

    int polychrome$handle();
}
