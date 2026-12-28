package net.ranold.polychrome.gpu;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;

// opengl: which light buffer each program's texel texture already reads, attaching it again is slow. render thread only
public final class TexelBinds {

    private static final Int2IntOpenHashMap ATTACHED = new Int2IntOpenHashMap();
    // current page and cell buffer, 0 = none
    private static int pages, cells;
    private static int bound;

    private TexelBinds() {
    }

    // buffer ids get reused after a delete, so any change starts over
    static void buffers(int pageHandle, int cellHandle) {
        if (pageHandle != pages || cellHandle != cells) {
            pages = pageHandle;
            cells = cellHandle;
            ATTACHED.clear();
        }
    }

    // a program was made: texture ids may be reused
    public static void clear() {
        ATTACHED.clear();
    }

    public static void bound(int texture) {
        bound = texture;
    }

    // false = this texture reads this buffer already
    public static boolean attach(int buffer) {
        if (buffer == 0 || buffer != pages && buffer != cells) {
            ATTACHED.remove(bound);
            return true;
        }
        return ATTACHED.put(bound, buffer) != buffer;
    }
}
