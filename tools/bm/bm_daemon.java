import java.io.*;
import java.lang.reflect.Method;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * bm 常驻编译服务。
 *
 * <p>为什么需要它：命令行 kotlinc 编译「2 行组件」也要 5.3 秒 —— 那 5 秒是 JVM 启动 +
 * 编译器类加载 + 内置符号库解析的固定开销，与代码量无关。51 个文件的工程编译 78 秒里，
 * 这笔税每次都要交一遍。
 *
 * <p>做法：起一个常驻 JVM，把 Kotlin 编译器类加载进内存；bm 每次构建通过本地 socket
 * 发一行 JSON 过来，这里就地反射调用 K2JVMCompiler.exec()。第二次构建起固定开销就没了。
 *
 * <p>协议（一行 JSON 请求 → 一行 JSON 响应）：
 * <pre>
 *   {"cmd":"ping"}                          → {"pong":true,"pid":123}
 *   {"cmd":"stop"}                          → {"bye":true}
 *   {"cwd":"/x","args":["-classpath",...]}  → {"code":0}  或  {"code":1,"out":"错误输出"}
 * </pre>
 *
 * <p>用法：java bm_daemon.java --port 17655 --cp compiler.jar;...

 */
public class bm_daemon {

    private static Method doExecute;
    private static Object compiler;
    private static String identity = "";

    public static void main(String[] argv) throws Exception {
        int port = 17655;
        for (int i = 0; i < argv.length; i++) {
            if ("--port".equals(argv[i]) && i + 1 < argv.length) port = Integer.parseInt(argv[++i]);
            else if ("--identity".equals(argv[i]) && i + 1 < argv.length) identity = argv[++i];
        }

        // 编译器主类必须已经在 classpath 上（由 bm.py 传 -cp 指定）
        Class<?> k2 = Class.forName("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler");
        compiler = k2.getDeclaredConstructor().newInstance();
        // K2 继承自 CLICompiler：2.4.x 只有 exec(PrintStream, String...) 这个入口，
        // 老的四参 exec(String, String[], PrintStream, PrintStream) 早已删除，
        // 反射找不到会抛 NoSuchMethodException 让 daemon 启动即崩。
        doExecute = k2.getMethod("exec", PrintStream.class, String[].class);

        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 8);
        System.err.println("[bm_daemon] ready on " + port + " pid=" + ProcessHandle.current().pid());

        while (true) {
            try (Socket s = server.accept()) {
                handle(s);
            } catch (Exception e) {
                System.err.println("[bm_daemon] " + e);
            }
        }
    }

    private static void handle(Socket s) throws Exception {
        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
        PrintWriter out = new PrintWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true);
        String line = in.readLine();
        if (line == null) return;

        Map<String, Object> req = parseJson(line);
        String cmd = (String) req.getOrDefault("cmd", "compile");

        if ("ping".equals(cmd)) {
            out.println("{\"pong\":true,\"pid\":" + ProcessHandle.current().pid() + ",\"identity\":\"" + identity + "\"}");
            return;
        }
        if ("stop".equals(cmd)) {
            out.println("{\"bye\":true}");
            out.flush();
            System.exit(0);
        }

        String cwd = (String) req.get("cwd");
        List<?> argList = (List<?>) req.get("args");
        String[] args = new String[argList == null ? 0 : argList.size()];
        for (int i = 0; i < args.length; i++) args[i] = String.valueOf(argList.get(i));

        String prevDir = System.getProperty("user.dir");
        if (cwd != null && !cwd.isEmpty()) System.setProperty("user.dir", cwd);

        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(buf, true, StandardCharsets.UTF_8);
        int code;
        try {
            Object r = doExecute.invoke(compiler, ps, args);
            // 2.4.x 的返回值是 ExitCode 枚举，不是数字；getCode() 才是退出码。
            code = (Integer) r.getClass().getMethod("getCode").invoke(r);
        } catch (Throwable t) {
            code = 1;
            t.printStackTrace(ps);
        } finally {
            if (prevDir != null) System.setProperty("user.dir", prevDir);
        }
        ps.flush();

        String text = buf.toString(StandardCharsets.UTF_8);
        out.println(jsonOf(code, text));
    }

    private static String jsonOf(int code, String text) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"code\":").append(code);
        if (code != 0 && text != null && !text.isEmpty()) {
            sb.append(",\"out\":\"");
            for (char c : text.toCharArray()) {
                switch (c) {
                    case '"': sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                        else sb.append(c);
                }
            }
            sb.append('"');
        }
        sb.append("}");
        return sb.toString();
    }

    /** 极简 JSON 解析：只覆盖本协议的 {"cmd":..,"cwd":..,"args":[..]} 形态。 */
    private static Map<String, Object> parseJson(String s) {
        Map<String, Object> m = new HashMap<>();
        int i = 0, n = s.length();
        while (i < n) {
            while (i < n && (Character.isWhitespace(s.charAt(i)) || s.charAt(i) == '{' || s.charAt(i) == ',')) i++;
            if (i >= n || s.charAt(i) == '}') break;
            if (s.charAt(i) != '"') { i++; continue; }
            int end = s.indexOf('"', i + 1);
            if (end < 0) break;
            String key = s.substring(i + 1, end);
            i = end + 1;
            while (i < n && (Character.isWhitespace(s.charAt(i)) || s.charAt(i) == ':')) i++;
            if (i < n && s.charAt(i) == '[') {
                List<String> arr = new ArrayList<>();
                i++;
                while (i < n && s.charAt(i) != ']') {
                    if (s.charAt(i) == '"') {
                        StringBuilder sb = new StringBuilder();
                        i++;
                        while (i < n && s.charAt(i) != '"') {
                            char c = s.charAt(i);
                            if (c == '\\' && i + 1 < n) {
                                char e = s.charAt(++i);
                                switch (e) {
                                    case 'n': sb.append('\n'); break;
                                    case 't': sb.append('\t'); break;
                                    case 'r': sb.append('\r'); break;
                                    case '"': sb.append('"'); break;
                                    case '\\': sb.append('\\'); break;
                                    default: sb.append(e);
                                }
                            } else sb.append(c);
                            i++;
                        }
                        i++;
                        arr.add(sb.toString());
                    } else i++;
                }
                m.put(key, arr);
            } else if (i < n && s.charAt(i) == '"') {
                StringBuilder sb = new StringBuilder();
                i++;
                while (i < n && s.charAt(i) != '"') {
                    char c = s.charAt(i);
                    if (c == '\\' && i + 1 < n) {
                        char e = s.charAt(++i);
                        switch (e) {
                            case 'n': sb.append('\n'); break;
                            case 't': sb.append('\t'); break;
                            case 'r': sb.append('\r'); break;
                            case '"': sb.append('"'); break;
                            case '\\': sb.append('\\'); break;
                            default: sb.append(e);
                        }
                    } else sb.append(c);
                    i++;
                }
                i++;
                m.put(key, sb.toString());
            } else {
                // 裸值，跳过
                while (i < n && s.charAt(i) != ',' && s.charAt(i) != '}') i++;
            }
        }
        return m;
    }
}
