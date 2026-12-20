package com.chat.websocket;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.logging.Logger;

/**
 * 极简静态资源服务器（StaticFileServer）。
 *
 * <p>基于 JDK 内置 {@link com.sun.net.httpserver.HttpServer}，用于向浏览器提供前端页面
 * （{@code web/} 目录）。启动后访问 {@code http://localhost:<port>} 即可。</p>
 *
 * <h2>两种资源来源</h2>
 * <ol>
 *     <li><b>文件系统</b>：优先从 {@code webRoot} 指定的目录读取。开发时修改
 *         HTML/CSS/JS 后刷新浏览器即可生效，无需重新打包；</li>
 *     <li><b>classpath</b>：文件系统找不到时回退到 classpath 中的 {@code web/} 资源，
 *         使 {@code java -jar} 部署即使没有携带外部 {@code web/} 目录也能正常提供页面。</li>
 * </ol>
 *
 * <p><b>安全：</b>路径归一化后强制校验仍位于根目录内，阻断 {@code ../} 目录穿越；
 * 只允许 GET/HEAD。<b>注意：</b>这是开发与内网部署用的轻量服务，
 * 生产环境建议用 Nginx 托管静态资源（可通过
 * {@code chat.server.http.enabled=false} 关闭本服务）。</p>
 *
 * @author java-socket-chat
 * @since 1.1.0
 */
public final class StaticFileServer {

    private static final Logger LOGGER = Logger.getLogger(StaticFileServer.class.getName());

    /** classpath 中前端资源的根路径。 */
    private static final String CLASSPATH_WEB_ROOT = "web/";

    private final HttpServer server;

    /** 文件系统资源根目录（绝对路径）。 */
    private final Path root;

    /**
     * 构造静态资源服务器。
     *
     * @param port    监听端口
     * @param webRoot 前端资源根目录（相对或绝对路径）
     * @throws IOException 创建服务器失败时抛出
     */
    public StaticFileServer(int port, String webRoot) throws IOException {
        this.root = Paths.get(webRoot).toAbsolutePath().normalize();
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 32);
        server.createContext("/", this::serve);
    }

    /**
     * 处理一次静态资源请求。
     *
     * @param exchange HTTP 交换对象
     */
    private void serve(HttpExchange exchange) {
        try {
            String method = exchange.getRequestMethod();
            if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                exchange.getResponseHeaders().set("Allow", "GET, HEAD");
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            String path = exchange.getRequestURI().getPath();
            if (path == null || path.isEmpty() || "/".equals(path)) {
                path = "/index.html";
            }
            // 统一归一化，防止 ../ 目录穿越
            String relative = Paths.get(path.substring(1)).normalize().toString().replace('\\', '/');
            if (relative.startsWith("..") || relative.contains("/../")) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }

            if (!relative.matches("index[.]html|runtime[.]js|(?:js|css|assets)/[a-zA-Z0-9_-]+[.](?:js|css|svg|woff2|webp|png)")) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            byte[] bytes = relative.equals("runtime.js") ?
                    ("globalThis.CHAT_WS_PORT=" + com.chat.config.ProjectConfig.webSocketPort() + ";")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8) : readFromFileSystem(relative);
            if (bytes == null) {
                bytes = readFromClasspath(relative);
            }
            if (bytes == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }

            exchange.getResponseHeaders().set("Content-Type", contentType(relative));
            // 避免浏览器继续加载旧版协议脚本。
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
            exchange.getResponseHeaders().set("Content-Security-Policy", "default-src 'self'; img-src 'self' data:; "
                    + "connect-src 'self' ws://127.0.0.1:" + com.chat.config.ProjectConfig.webSocketPort()
                    + " ws://localhost:" + com.chat.config.ProjectConfig.webSocketPort()
                    + "; frame-ancestors 'none'; style-src 'self' 'unsafe-inline'; base-uri 'none'; object-src 'none'; form-action 'self'");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            if ("HEAD".equalsIgnoreCase(method)) {
                exchange.sendResponseHeaders(200, -1);
                return;
            }
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        } catch (IOException e) {
            LOGGER.fine("静态资源响应失败: " + e.getMessage());
            try {
                exchange.sendResponseHeaders(500, -1);
            } catch (IOException ignored) {
                // 响应头已经发出，无法再写状态码
            }
        } finally {
            exchange.close();
        }
    }

    /**
     * 从文件系统读取资源。
     *
     * @param relative 相对于根目录的路径
     * @return 文件内容；不存在或越界时返回 {@code null}
     */
    private byte[] readFromFileSystem(String relative) {
        try {
            Path file = root.resolve(relative).normalize();
            if (!file.startsWith(root) || !Files.isRegularFile(file) || !file.toRealPath().startsWith(root.toRealPath())) {
                return null;
            }
            return Files.readAllBytes(file);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 从 classpath 读取资源（{@code java -jar} 部署时的兜底来源）。
     *
     * @param relative 相对于 web 根目录的路径
     * @return 资源内容；不存在时返回 {@code null}
     */
    private byte[] readFromClasspath(String relative) {
        String resource = CLASSPATH_WEB_ROOT + relative;
        try (InputStream in = StaticFileServer.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                return null;
            }
            return in.readAllBytes();
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 启动服务器。
     */
    public void requireResources() throws IOException {
        for (String item : java.util.List.of("index.html", "css/style.css", "js/app.js", "js/view.js",
                "js/model.js", "js/panels.js", "assets/mark.svg", "assets/sky.svg")) {
            if (readFromFileSystem(item) == null && readFromClasspath(item) == null)
                throw new IOException("missing web asset");
        }
    }

    public void start() {
        server.start();
    }

    /**
     * 停止服务器（幂等）。
     */
    public void stop() {
        server.stop(0);
    }

    /**
     * 根据文件扩展名推断 Content-Type。
     *
     * @param name 资源名
     * @return MIME 类型
     */
    private static String contentType(String name) {
        String lower = name.toLowerCase();
        if (lower.endsWith(".html") || lower.endsWith(".htm")) {
            return "text/html; charset=utf-8";
        }
        if (lower.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        if (lower.endsWith(".js")) {
            return "application/javascript; charset=utf-8";
        }
        if (lower.endsWith(".json")) {
            return "application/json; charset=utf-8";
        }
        if (lower.endsWith(".svg")) {
            return "image/svg+xml";
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".gif")) {
            return "image/gif";
        }
        if (lower.endsWith(".webp")) {
            return "image/webp";
        }
        if (lower.endsWith(".ico")) {
            return "image/x-icon";
        }
        if (lower.endsWith(".woff2")) {
            return "font/woff2";
        }
        if (lower.endsWith(".txt") || lower.endsWith(".md")) {
            return "text/plain; charset=utf-8";
        }
        return "application/octet-stream";
    }
}
