package org.webshell.ssh;

/** 批量执行 exec 通道结果 */
public record ExecResult(Integer exitCode, String stdout, String stderr,
                         boolean timedOut, long durationMs, boolean truncated) {

    public boolean ok() { return !timedOut && exitCode != null && exitCode == 0; }
}
