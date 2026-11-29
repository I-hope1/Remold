package cg;

import remold.annotation.OnReload;

public class Gen {
    public static int RELOADS = 0;
    public int applied = 1;

    public String gen() {
        return "gen-v2";
    }

    @OnReload
    static void onReload() {
        RELOADS = RELOADS + 1;
    }
}
