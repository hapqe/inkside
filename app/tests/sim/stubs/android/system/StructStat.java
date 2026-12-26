package android.system;

public final class StructStat {
    public final int st_mode;
    public final long st_size;
    public final StructTimespec st_mtim;

    StructStat(int mode, long size, long ms) {
        st_mode = mode;
        st_size = size;
        st_mtim = new StructTimespec(Math.floorDiv(ms, 1000L), Math.floorMod(ms, 1000L) * 1_000_000L);
    }
}
