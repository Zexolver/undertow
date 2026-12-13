package io.github.zexolver.undertow;

interface IShellService {
    // Shizuku's reserved transaction for tearing down a user service.
    void destroy() = 16777114;
    // Runs `sh -c cmd`; returns exit code followed by "\n" and combined output.
    String exec(String cmd) = 1;
}
