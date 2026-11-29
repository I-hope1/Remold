package cg;

import remold.annotation.OnReload;

/** Concurrent-trigger fixture: {@code RELOADS} counts how many rounds really applied. */
public class Gen {
    public static int RELOADS = 0;

    public String gen() {
        return "gen-v1";
    }

    @OnReload
    static void onReload() {
        RELOADS = RELOADS + 1;
    }
}
