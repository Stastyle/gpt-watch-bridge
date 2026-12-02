package com.stastyle.gptwatchbridge;

/**
 * The privileged link, hosted in a Shizuku user service (shell identity). Every call returns a
 * RESULT line (see ResultLine) so the client logs exactly what the service saw.
 */
interface IBridgeLink {
    /** Shizuku calls this when the service is unbound; the process must exit. */
    void destroy() = 16777114;

    /** commMode: 0 none, 1 hold MODE_IN_COMMUNICATION + silent voice track, 2 also a voice recorder. */
    String start(String address, int timeoutMs, int commMode) = 1;
    String stop(String address) = 2;
    String status() = 3;
    boolean isHeld() = 4;
    /** Injects KEYCODE_ASSIST as the shell user (opens the default assistant, ChatGPT). */
    String assist() = 5;
}
