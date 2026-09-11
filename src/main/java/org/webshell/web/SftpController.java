package org.webshell.web;

import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.webshell.security.AppUserDetails;
import org.webshell.service.SftpService;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** SFTP 文件管理（F7）：所有请求经属主/ACL 可见性校验（S11）。 */
@RestController
@RequestMapping("/api/hosts/{hostId}/sftp")
public class SftpController {

    private final SftpService sftpService;

    public SftpController(SftpService sftpService) {
        this.sftpService = sftpService;
    }

    public record RenameRequest(@NotBlank String path, @NotBlank String newName) {}
    public record DeleteRequest(@NotBlank String path) {}
    public record ChmodRequest(@NotBlank String path, @NotBlank String mode) {}

    private static AppUserDetails user(Authentication auth) {
        return (AppUserDetails) auth.getPrincipal();
    }

    @GetMapping("/list")
    public SftpService.ListResult list(@PathVariable Long hostId,
                                       @RequestParam(required = false) String path,
                                       Authentication auth) {
        return sftpService.list(user(auth), hostId, path);
    }

    /** 流式下载（F7.2：独立 HTTP 接口，非 WS）；句柄随响应写出完毕关闭 */
    @GetMapping("/download")
    public ResponseEntity<StreamingResponseBody> download(@PathVariable Long hostId,
                                                          @RequestParam String path,
                                                          Authentication auth) {
        SftpService.DownloadHandle handle = sftpService.download(user(auth), hostId, path);
        StreamingResponseBody body = out -> {
            try (handle) {
                handle.in().transferTo(out);
                out.flush();
            }
        };
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        contentDisposition(handle.fileName()))
                .contentLength(handle.size())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(body);
    }

    /** multipart 上传：dir（目标目录，绝对路径）+ file */
    @PostMapping("/upload")
    public Map<String, Object> upload(@PathVariable Long hostId,
                                      @RequestParam String dir,
                                      @RequestParam("file") MultipartFile file,
                                      Authentication auth) throws Exception {
        try (var in = file.getInputStream()) {
            long bytes = sftpService.upload(user(auth), hostId, dir,
                    file.getOriginalFilename(), in);
            return Map.of("bytes", bytes);
        }
    }

    @PostMapping("/rename")
    public Map<String, Object> rename(@PathVariable Long hostId, @RequestBody RenameRequest req,
                                      Authentication auth) {
        sftpService.rename(user(auth), hostId, req.path(), req.newName());
        return Map.of("ok", true);
    }

    @PostMapping("/delete")
    public Map<String, Object> delete(@PathVariable Long hostId, @RequestBody DeleteRequest req,
                                      Authentication auth) {
        sftpService.delete(user(auth), hostId, req.path());
        return Map.of("ok", true);
    }

    @PostMapping("/chmod")
    public Map<String, Object> chmod(@PathVariable Long hostId, @RequestBody ChmodRequest req,
                                     Authentication auth) {
        sftpService.chmod(user(auth), hostId, req.path(), req.mode());
        return Map.of("ok", true);
    }

    /** RFC 5987：中文等非 ASCII 文件名的 attachment 下载头 */
    private static String contentDisposition(String fileName) {
        String ascii = fileName.replaceAll("[^A-Za-z0-9._-]", "_");
        String encoded = java.net.URLEncoder.encode(fileName, StandardCharsets.UTF_8)
                .replace("+", "%20");
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded;
    }
}
