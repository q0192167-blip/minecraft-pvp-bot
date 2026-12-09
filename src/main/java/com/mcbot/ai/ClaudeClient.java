package com.mcbot.ai;

import com.google.gson.*;
import net.minecraft.client.Minecraft;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * ClaudeClient — sends the player's goal to the Claude API and returns
 * a list of tasks as JSON for the TaskQueue to execute.
 *
 * ─── SETUP ───────────────────────────────────────────────────────────────
 * 在 config/mcbot-brain.json 里配置网关、模型和 Key（自由切换，无需重新构建）：
 *   {"apiUrl":"http://127.0.0.1:7863/v1/chat/completions","model":"cn:deepseek-v4.1-flash","apiKey":"..."}
 * 不写配置文件则用下面的默认值。
 * ─────────────────────────────────────────────────────────────────────────
 */
public class ClaudeClient {

    // 可配置：从 config/mcbot-brain.json 读取，改配置即可切换网关/模型/Key
    private static String apiUrl   = "http://127.0.0.1:7863/v1/chat/completions";
    private static String model    = "cn:deepseek-v4.1-flash";
    private static String apiKey   = "sk-98d3359e3b0ba67926e4bdd9a8a3293f96bdb8f6";
    private static final int MAX_TOKENS = 1024;

    private static final Gson GSON = new GsonBuilder().create();

    // 记忆：保留最近的目标，让 AI 有上下文
    private static final List<String> HISTORY = new ArrayList<>();
    private static final int HISTORY_MAX = 5;

    static {
        loadConfig();
    }

    private static void loadConfig() {
        File cfgFile = new File("config/mcbot-brain.json");
        if (!cfgFile.exists()) return;
        try (Reader reader = new FileReader(cfgFile, StandardCharsets.UTF_8)) {
            JsonObject cfg = GSON.fromJson(reader, JsonObject.class);
            if (cfg.has("apiUrl")) apiUrl = cfg.get("apiUrl").getAsString();
            if (cfg.has("model"))  model  = cfg.get("model").getAsString();
            if (cfg.has("apiKey")) apiKey = cfg.get("apiKey").getAsString();
        } catch (Exception e) {
            // 配置读取失败则用默认值
        }
    }

    /**
     * Sends the player's natural-language goal to Claude.
     * Returns a CompletableFuture<String> with the raw JSON task list.
     * Call this off the main thread.
     */
    public static CompletableFuture<String> planTasks(String playerGoal, String inventorySummary, String position) {
        return CompletableFuture.supplyAsync(() -> {
            String key = resolveKey();
            if (key.isBlank()) {
                return errorJson("No API key set. Paste your key into ClaudeClient.java or set MC_BOT_CLAUDE_KEY env var.");
            }

            String systemPrompt = buildSystemPrompt();
            String userMessage  = buildUserMessage(playerGoal, inventorySummary, position);
            // 记录历史（保留最近 5 条，供下次作为上下文）
            HISTORY.add(playerGoal);
            while (HISTORY.size() > HISTORY_MAX) HISTORY.remove(0);

            try {
                String requestBody = buildRequestBody(systemPrompt, userMessage);
                String response = sendRequest(key, requestBody);
                return extractContent(response);
            } catch (Exception e) {
                return errorJson("API error: " + e.getMessage());
            }
        });
    }

    // ── Request building ──────────────────────────────────────────────────

    private static String buildUserMessage(String goal, String inventory, String position) {
        StringBuilder sb = new StringBuilder();
        if (!HISTORY.isEmpty()) {
            sb.append("Previous goals (context of earlier requests):\n");
            for (String h : HISTORY) {
                sb.append("- ").append(h).append("\n");
            }
            sb.append("\n");
        }
        sb.append("Player current position (x,y,z): ").append(position).append("\n");
        sb.append("Player goal: ").append(goal).append("\n\nInventory: ").append(inventory);
        return sb.toString();
    }

    private static String buildSystemPrompt() {
        return """
                You are the AI brain of a Minecraft bot. Given a player's goal, output ONLY a JSON array of tasks.
                Each task has: {"type":"GATHER|TRAVEL|MINE|SCAN|NAVIGATE|FARM|BUILD|FIGHT|EXPLORE|WAIT|CHAT","description":"...","args":["..."]}

                PLANNING RULES (follow in order):
                1. Break the goal into the fewest tasks (3-6 max). One clear action per task.
                2. Order matters: prepare materials → move to the spot → do the action → report done.
                3. If the goal needs blocks/items the player lacks, add a GATHER task FIRST.
                4. For any action at a distant spot (>20 blocks), add a TRAVEL task BEFORE that action.
                5. Always end with a CHAT task that reports what was done.

                TASK TYPES:
                - GATHER: collect N of a resource. args[0]=resource, args[1]=count.
                  resources: diamond, iron, gold, copper, coal, redstone, lapis, emerald, ancient, obsidian, stone, dirt, sand, wood
                - TRAVEL: route to coordinates and stop. args=["x","z"] or ["x","y","z"]
                - MINE: keep mining an ore forever (no count). args[0]=ore name
                - SCAN: scan surrounding blocks for ores. args[0]=radius (default 16). Use to locate ores before mining.
                - CRAFT: craft at a crafting table. args[0]=item, args[1]=count
                - BUILD: build a structure. args[0]=shape, then sizes/coords:
                  platform(W,L) flat floor at feet; wall(W,H) in front; pillar(W,H); box(W,L,H hollow);
                  fill(x1,z1,x2,z2,y) flat rectangle fill between two X/Z corners at fixed Y.
                  Example: ["fill","-235","-516","-192","-448","144"] fills that rectangle at Y=144.
                - FARM / FIGHT / EXPLORE: no args
                - WAIT: args[0] = ticks
                - CHAT: args[0] = message to report

                HARD CONSTRAINTS (always obey):
                - You are a client-side bot: you can only SEE and ACT within ~6 blocks of the player. No distant vision.
                - Placing blocks only works within ~6 blocks. For distant build/fill, TRAVEL close FIRST, then build.
                - Do NOT invent coordinates. Use explicit coords from the goal; otherwise build/fill relative to the player's current position.
                - Use ONLY materials listed in the player's Inventory. If missing, GATHER first. Never assume unlimited blocks.
                - Skip any task that is impossible (e.g. fill a spot the player cannot reach); report it instead.

                Output ONLY the JSON array. No explanation, no markdown.
                """;
    }

    private static String buildRequestBody(String system, String user) {
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("max_tokens", MAX_TOKENS);

        JsonArray messages = new JsonArray();
        JsonObject sysMsg = new JsonObject();
        sysMsg.addProperty("role", "system");
        sysMsg.addProperty("content", system);
        messages.add(sysMsg);
        JsonObject userMsg = new JsonObject();
        userMsg.addProperty("role", "user");
        userMsg.addProperty("content", user);
        messages.add(userMsg);
        body.add("messages", messages);

        return GSON.toJson(body);
    }

    private static String sendRequest(String apiKey, String body) throws Exception {
        URL url = new URL(apiUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        conn.setDoOutput(true);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(20000);

        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
        }

        int status = conn.getResponseCode();
        InputStream is = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String response = "";
        if (is != null) response = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        if (status >= 400) throw new IOException("HTTP " + status + ": " + response);
        return response;
    }

    private static String extractContent(String response) {
        JsonObject obj = GSON.fromJson(response, JsonObject.class);
        JsonArray choices = obj.getAsJsonArray("choices");
        if (choices != null && !choices.isEmpty()) {
            return choices.get(0).getAsJsonObject().get("message").getAsJsonObject().get("content").getAsString();
        }
        return errorJson("Empty response from API");
    }

    private static String resolveKey() {
        return apiKey;
    }

    private static String errorJson(String msg) {
        return "[{\"type\":\"CHAT\",\"description\":\"Error\",\"args\":[\"[MC BOT Brain Error] " + msg + "\"]}]";
    }
}
