/*
 * SPDX-License-Identifier: AGPL-3.0-only
 * 陪练棋盘 Web 移植新增代码：零依赖 HTTP 后端。
 * 规则与 AI 复用上游 com.autogo 纯 Java 类（见 README 的上游 commit）。
 * 无状态 API：客户端发完整着法历史，服务端重放校验后调引擎。
 */
package web;

import com.autogo.Board;
import com.autogo.GomokuBoard;
import com.autogo.GtpEngine;
import com.autogo.JunqiAI;
import com.autogo.JunqiBoard;
import com.autogo.LocalGomokuAI;
import com.autogo.RapfiGomokuEngine;
import com.autogo.SudokuGame;
import com.autogo.XiangqiAI;
import com.autogo.XiangqiBoard;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

public final class Server {
    private static final int MAX_BODY = 256 * 1024;
    // 围棋 B10 流畅档位：visits + maxTime(秒) 双封顶（快 20/1s、普通 60/2.5s、强 150/6s）
    private static final int[] GO_VISITS = {20, 60, 150};
    private static final double[] GO_MAXTIME = {1.0, 2.5, 6.0};

    private final Path webDir;
    private final KataGo katago = new KataGo();
    private final Rapfi rapfi = new Rapfi();
    private final Object engineLock = new Object(); // 单人用：引擎请求串行

    private Server(Path webDir) { this.webDir = webDir; }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(env("PORT", "8790"));
        Path web = Path.of(env("WEB_DIR", "web"));
        Server s = new Server(web);
        HttpServer http = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
        http.createContext("/", s::handle);
        http.setExecutor(Executors.newFixedThreadPool(4));
        http.start();
        System.out.println("peilian-qipan-web listening on :" + port
                + " katago=" + KataGo.bin() + " rapfi=" + Rapfi.bin());
    }

    private static String env(String k, String def) {
        String v = System.getenv(k);
        return v == null || v.isEmpty() ? def : v;
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            if (path.equals("/") || path.equals("/index.html")) { serveIndex(ex); return; }
            if (path.equals("/health")) { json(ex, 200, Json.map("ok", true,
                    "katago", new File(KataGo.bin()).canExecute(),
                    "rapfi", new File(Rapfi.bin()).canExecute())); return; }
            if (!path.startsWith("/api/")) { json(ex, 404, err("not found")); return; }
            if (!ex.getRequestMethod().equals("POST")) { json(ex, 405, err("POST only")); return; }
            byte[] body = ex.getRequestBody().readNBytes(MAX_BODY + 1);
            if (body.length > MAX_BODY) { json(ex, 413, err("请求体过大")); return; }
            Map<String, Object> req = Json.obj(Json.parse(new String(body, StandardCharsets.UTF_8)));
            Object resp;
            switch (path) {
                case "/api/go": resp = go(req); break;
                case "/api/gomoku": resp = gomoku(req); break;
                case "/api/xiangqi": resp = xiangqi(req); break;
                case "/api/junqi": resp = junqi(req); break;
                case "/api/sudoku/new": resp = sudokuNew(req); break;
                case "/api/sudoku/check": resp = sudokuCheck(req); break;
                case "/api/sudoku/hint": resp = sudokuHint(req); break;
                default: json(ex, 404, err("unknown api")); return;
            }
            json(ex, 200, resp);
        } catch (IllegalArgumentException | Board.IllegalMove | GomokuBoard.IllegalMove e) {
            json(ex, 400, err(String.valueOf(e.getMessage())));
        } catch (Exception e) {
            e.printStackTrace();
            json(ex, 500, err("服务器错误：" + e.getMessage()));
        }
    }

    private static Map<String, Object> err(String m) { return Json.map("error", m); }

    private void serveIndex(HttpExchange ex) throws IOException {
        Path f = webDir.resolve("index.html");
        byte[] data = Files.readAllBytes(f);
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, data.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(data); }
    }

    private void json(HttpExchange ex, int code, Object v) throws IOException {
        byte[] data = Json.stringify(v).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, data.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(data); }
    }

    private static int level(Map<String, Object> req) {
        int l = Json.getInt(req, "level", 1);
        return Math.max(0, Math.min(2, l));
    }

    // ---------------- 围棋 ----------------
    // req: {size:9|13|19, level, aiColor:1黑|2白, wantAi, moves:[[color,point],...]} point=-1 停一手
    private Object go(Map<String, Object> req) throws Exception {
        int size = Json.getInt(req, "size", 19);
        if (size != 9 && size != 13 && size != 19) throw new IllegalArgumentException("围棋路数须为 9/13/19");
        int aiColor = Json.getInt(req, "aiColor", Board.WHITE);
        double komi = size == 19 ? 7.5 : 6.5;
        Board b = new Board(size, komi);
        for (int[] mv : Json.moves(req, "moves", 2)) b.play(mv[0], mv[1]);

        String aiMove = null;
        boolean over = endsWithTwoPass(b);
        if (Json.getBool(req, "wantAi", false) && !over) {
            synchronized (engineLock) {
                aiMove = katago.genmove(b, aiColor, level(req));
            }
            if (aiMove.equalsIgnoreCase("resign")) {
                return goState(b, null, true, (aiColor == Board.BLACK ? "白" : "黑") + "胜（对方认输）");
            }
            b.play(aiColor, Board.gtpToPoint(aiMove, size));
            over = endsWithTwoPass(b);
        }
        return goState(b, aiMove, over, over ? b.resultString() : "");
    }

    private Object goState(Board b, String aiMove, boolean over, String result) {
        return Json.map("grid", Json.list(b.grid), "size", b.size,
                "capturesBlack", b.captures[Board.BLACK], "capturesWhite", b.captures[Board.WHITE],
                "aiMove", aiMove, "gameOver", over, "result", result);
    }

    private static boolean endsWithTwoPass(Board b) {
        int n = b.moves.size();
        return n >= 2 && b.moves.get(n - 1)[1] == Board.PASS && b.moves.get(n - 2)[1] == Board.PASS;
    }

    /** KataGo 子进程管理：懒启动、崩溃自动重启一次、逐手 kata-set-param 调档位。 */
    private static final class KataGo {
        private GtpEngine engine;
        private int curSize = -1;

        static String bin() { return env("KATAGO_BIN", "/app/engines/katago"); }
        static String model() { return env("KATAGO_MODEL", "/app/engines/model_b10c128.txt.gz"); }
        static String config() { return env("KATAGO_CONFIG", "/app/config/katago-gtp.cfg"); }

        synchronized String genmove(Board b, int aiColor, int level) throws Exception {
            try {
                return genmoveOnce(b, aiColor, level);
            } catch (Exception e) {
                closeQuietly(); // 崩溃/超时后重启一次再试
                return genmoveOnce(b, aiColor, level);
            }
        }

        private String genmoveOnce(Board b, int aiColor, int level) throws Exception {
            ensureStarted();
            if (curSize != b.size) { engine.boardsize(b.size); curSize = b.size; }
            engine.clearBoard();
            engine.komi(b.komi);
            for (int[] mv : b.moves) engine.play(mv[0], Board.pointToGtp(mv[1], b.size));
            engine.send("kata-set-param maxVisits " + GO_VISITS[level], 10_000);
            engine.send("kata-set-param maxTime " + GO_MAXTIME[level], 10_000);
            long timeoutMs = (long) (GO_MAXTIME[level] * 1000) + 30_000;
            return engine.genmove(aiColor, timeoutMs);
        }

        private void ensureStarted() throws Exception {
            if (engine != null && engine.isAlive()) return;
            closeQuietly();
            if (!new File(bin()).canExecute())
                throw new IllegalStateException("KataGo 二进制不存在或不可执行：" + bin());
            List<String> args = Arrays.asList("gtp", "-model", model(), "-config", config());
            engine = new GtpEngine(bin(), args, new File("/tmp/katago-stderr.log"));
            curSize = -1;
            engine.send("name", 120_000); // 握手，含模型加载
        }

        private void closeQuietly() {
            if (engine != null) { try { engine.close(); } catch (Exception ignored) {} engine = null; }
        }
    }

    // ---------------- 五子棋 ----------------
    // req: {size:13|15|19, forbidden, level, aiColor, wantAi, moves:[[color,point],...]}
    private Object gomoku(Map<String, Object> req) {
        int size = Json.getInt(req, "size", 15);
        if (size != 13 && size != 15 && size != 19) throw new IllegalArgumentException("五子棋路数须为 13/15/19");
        boolean forbidden = Json.getBool(req, "forbidden", false);
        int aiColor = Json.getInt(req, "aiColor", GomokuBoard.WHITE);
        GomokuBoard b = GomokuBoard.replay(Json.moves(req, "moves", 2), size, forbidden);

        Integer aiMove = null;
        String engineName = "";
        if (Json.getBool(req, "wantAi", false) && !b.gameOver) {
            synchronized (engineLock) {
                int[] r = rapfi.genmove(b, aiColor, level(req));
                aiMove = r[0];
                engineName = r[1] == 1 ? "Rapfi" : "内置AI";
            }
            if (aiMove >= 0) b.play(aiColor, aiMove);
        }
        return Json.map("grid", Json.list(b.grid), "size", size, "aiMove", aiMove,
                "engine", engineName, "gameOver", b.gameOver, "winner", b.winner,
                "result", b.endReason, "winLine", b.winLine == null ? null : Json.list(b.winLine));
    }

    /** Rapfi（仅 15 路、且二进制存在时）优先，否则内置 LocalGomokuAI 降级。 */
    private static final class Rapfi {
        private RapfiGomokuEngine engine;
        static String bin() { return env("RAPFI_BIN", "/app/engines/pbrain-rapfi"); }

        /** 返回 {point, 1=Rapfi 0=内置}。 */
        synchronized int[] genmove(GomokuBoard b, int aiColor, int level) {
            if (b.size == 15 && new File(bin()).canExecute()) {
                try {
                    if (engine == null) engine = new RapfiGomokuEngine(bin());
                    engine.setLevel(level);
                    return new int[]{engine.genmove(b, aiColor), 1};
                } catch (RuntimeException e) {
                    if (engine != null) { try { engine.close(); } catch (Exception ignored) {} engine = null; }
                    // 落到内置 AI，不让整局崩掉
                }
            }
            LocalGomokuAI local = new LocalGomokuAI();
            local.setLevel(level);
            return new int[]{local.genmove(b, aiColor), 0};
        }
    }

    // ---------------- 象棋（内置 XiangqiAI，非原版象眼） ----------------
    // req: {level, wantAi, moves:[[fr,fc,tr,tc],...]} 玩家红、AI 黑
    private Object xiangqi(Map<String, Object> req) {
        XiangqiBoard b = new XiangqiBoard();
        for (int[] mv : Json.moves(req, "moves", 4)) {
            if (!b.play(mv[0], mv[1], mv[2], mv[3]))
                throw new IllegalArgumentException("象棋着法非法：" + Arrays.toString(mv));
        }
        List<Object> aiMove = null;
        if (Json.getBool(req, "wantAi", false) && !b.gameOver()) {
            if (b.sideToMove() != XiangqiBoard.BLACK)
                throw new IllegalArgumentException("还没轮到黑方（AI）走");
            XiangqiAI ai = new XiangqiAI();
            ai.setLevel(level(req));
            int[] mv;
            synchronized (engineLock) { mv = ai.genmove(b); }
            if (mv != null) {
                if (!b.play(mv[0], mv[1], mv[2], mv[3]))
                    throw new IllegalStateException("象棋 AI 给出非法着法");
                aiMove = Json.list(mv);
            }
        }
        List<Object> grid = new ArrayList<>();
        for (int r = 0; r < XiangqiBoard.ROWS; r++)
            for (int c = 0; c < XiangqiBoard.COLS; c++) grid.add(b.at(r, c));
        List<Object> legal = new ArrayList<>();
        if (!b.gameOver())
            for (int[] mv : b.legalMoves(b.sideToMove())) legal.add(Json.list(mv));
        return Json.map("grid", grid, "aiMove", aiMove, "sideToMove", b.sideToMove(),
                "legalMoves", legal, "gameOver", b.gameOver(), "winner", b.winner(),
                "result", b.gameOver() ? b.resultString() : "",
                "inCheck", b.inCheck(b.sideToMove()));
    }

    // ---------------- 军棋 ----------------
    // req: {seed, flip, level, phase:"setup"|"battle", swaps:[[r1,c1,r2,c2],...],
    //       moves:[[fr,fc,tr,tc],...] 红黑交替, wantAi}
    // 响应只含玩家（红）可见信息：敌方未亮出的子 type=null。
    private Object junqi(Map<String, Object> req) {
        long seed = Json.getLong(req, "seed", 0);
        boolean flip = Json.getBool(req, "flip", false);
        JunqiBoard b = new JunqiBoard(seed, flip);
        String phase = String.valueOf(req.getOrDefault("phase", "battle"));
        if (!flip) {
            for (int[] sw : Json.moves(req, "swaps", 4))
                b.swapOwn(JunqiBoard.RED, sw[0], sw[1], sw[2], sw[3]); // 非法交换忽略，保持局面可用
            if (phase.equals("setup")) return junqiState(b, null, "", "");
            b.beginBattle();
        }
        String playerBattle = "";
        List<int[]> moves = Json.moves(req, "moves", 4);
        for (int i = 0; i < moves.size(); i++) {
            int side = i % 2 == 0 ? JunqiBoard.RED : JunqiBoard.BLACK;
            int[] mv = moves.get(i);
            int res = b.play(side, mv[0], mv[1], mv[2], mv[3]);
            if (res < 0) throw new IllegalArgumentException("军棋着法非法（第 " + (i + 1) + " 手）");
            if (i == moves.size() - 1 && side == JunqiBoard.RED) playerBattle = b.lastBattle();
        }
        List<Object> aiMove = null;
        String aiBattle = "";
        if (Json.getBool(req, "wantAi", false) && !b.gameOver()) {
            if (b.sideToMove() != JunqiBoard.BLACK)
                throw new IllegalArgumentException("还没轮到黑方（AI）走");
            JunqiAI ai = new JunqiAI();
            ai.setLevel(level(req));
            int[] mv;
            synchronized (engineLock) { mv = ai.genmove(b); }
            if (mv != null) {
                int res = b.play(JunqiBoard.BLACK, mv[0], mv[1], mv[2], mv[3]);
                if (res < 0) throw new IllegalStateException("军棋 AI 给出非法着法");
                aiMove = Json.list(mv);
                aiBattle = b.lastBattle();
            }
        }
        return junqiState(b, aiMove, playerBattle, aiBattle);
    }

    private Object junqiState(JunqiBoard b, List<Object> aiMove, String playerBattle, String aiBattle) {
        List<Object> cells = new ArrayList<>();
        for (int r = 0; r < JunqiBoard.ROWS; r++) {
            for (int c = 0; c < JunqiBoard.COLS; c++) {
                JunqiBoard.Pc p = b.at(r, c);
                if (p == null) { cells.add(null); continue; }
                boolean visible = p.side == JunqiBoard.RED || p.revealed;
                cells.add(Json.map("side", p.side,
                        "type", visible ? p.type : null,
                        "name", visible ? JunqiBoard.typeName(p.type) : null,
                        "revealed", p.revealed, "faceDown", p.faceDown, "moved", p.moved));
            }
        }
        List<Object> legal = new ArrayList<>();
        if (!b.gameOver() && !b.isSetupPhase() && b.sideToMove() == JunqiBoard.RED)
            for (int[] mv : b.legalMoves(JunqiBoard.RED)) legal.add(Json.list(mv));
        String result = "";
        if (b.gameOver()) result = b.result() == 1 ? "红胜" : b.result() == 2 ? "黑胜" : "和棋";
        return Json.map("cells", cells, "legalMoves", legal, "aiMove", aiMove,
                "playerBattle", playerBattle, "aiBattle", aiBattle,
                "sideToMove", b.sideToMove(), "setupPhase", b.isSetupPhase(),
                "gameOver", b.gameOver(), "result", result);
    }

    // ---------------- 数独（种子确定性生成，服务端校验，不下发答案） ----------------
    private Object sudokuNew(Map<String, Object> req) {
        int diff = Math.max(0, Math.min(2, Json.getInt(req, "diff", 1)));
        long seed = Json.getLong(req, "seed", System.nanoTime());
        SudokuGame g = new SudokuGame(diff, seed);
        return Json.map("diff", diff, "seed", seed, "givens", Json.list(g.givenSnapshot()),
                "clues", g.clues());
    }

    private SudokuGame sudokuFrom(Map<String, Object> req) {
        int diff = Math.max(0, Math.min(2, Json.getInt(req, "diff", 1)));
        return new SudokuGame(diff, Json.getLong(req, "seed", 0));
    }

    private Object sudokuCheck(Map<String, Object> req) {
        SudokuGame g = sudokuFrom(req);
        List<Object> board = Json.arr(req, "board");
        if (board.size() != 81) throw new IllegalArgumentException("board 须为 81 格");
        List<Object> wrong = new ArrayList<>();
        int filled = 0;
        for (int i = 0; i < 81; i++) {
            int v = board.get(i) instanceof Number ? ((Number) board.get(i)).intValue() : 0;
            if (v != 0) {
                filled++;
                if (v != g.solutionAt(i / 9, i % 9)) wrong.add(i);
            }
        }
        return Json.map("wrong", wrong, "filled", filled,
                "solved", filled == 81 && wrong.isEmpty());
    }

    private Object sudokuHint(Map<String, Object> req) {
        SudokuGame g = sudokuFrom(req);
        List<Object> board = Json.arr(req, "board");
        for (int i = 0; i < 81 && i < board.size(); i++) {
            int v = board.get(i) instanceof Number ? ((Number) board.get(i)).intValue() : 0;
            if (!g.isGiven(i / 9, i % 9) && v != g.solutionAt(i / 9, i % 9))
                return Json.map("index", i, "value", g.solutionAt(i / 9, i % 9));
        }
        return Json.map("index", -1, "value", 0);
    }
}
