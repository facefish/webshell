package org.webshell.ssh;

/** 批量执行 exec 通道结果。v0.8（F12）：cancelled = 等待远端命令期间任务被取消，
 *  通道已关闭、exitCode 必为 null，stdout/stderr 为中止前收到的部分输出。 */
public record ExecResult(Integer exitCode, String stdout, String stderr,
                         boolean timedOut, long durationMs, boolean truncated, String error,
                         boolean cancelled) {

    /** v0.7 及之前的 7 参构造点兼容（非取消路径） */
    public ExecResult(Integer exitCode, String stdout, String stderr,
                      boolean timedOut, long durationMs, boolean truncated, String error) {
        this(exitCode, stdout, stderr, timedOut, durationMs, truncated, error, false);
    }

    public boolean ok() { return !timedOut && !cancelled && exitCode != null && exitCode == 0; }
}
