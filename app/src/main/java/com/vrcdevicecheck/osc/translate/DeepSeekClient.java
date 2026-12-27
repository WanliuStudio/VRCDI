package com.vrcdevicecheck.osc.translate;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 云端 API 客户端（纯 HttpURLConnection，不引入第三方网络库）。
 * 类名沿用 DeepSeekClient 只为兼容旧引用，实际支持多家服务商，全部是云端接口，不做本地部署。
 *
 * 协议：
 *  - PROTO_DEEPSEEK_ASR：POST {base}/tools/asr            multipart file → {text}
 *  - PROTO_OPENAI_ASR：  POST {base}/audio/transcriptions multipart file + model → {text}
 *  - PROTO_OPENAI_CHAT： POST {base}/chat/completions     OpenAI 兼容，取 choices[0].message.content
 *  - PROTO_DEEPL：       POST {base}/v2/translate         DeepL 专有 JSON 协议
 *
 * 所有方法都会阻塞，必须在子线程调用。异常统一抛 ApiException，由上层翻译成界面文案。
 */
public final class DeepSeekClient {

    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 45000;
    /** 开启思考模式后模型要先推理再回答，读超时放宽（DeepSeek 思考档位 max 时可能明显变慢） */
    private static final int READ_TIMEOUT_THINKING_MS = 120000;
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String USER_AGENT = "VRCDI-Android";
    /** OpenCode Go 网关要求的会话标识（进程内稳定即可） */
    private static final String OPENCODE_SESSION = "vrcdi-" + UUID.randomUUID();
    /**
     * 思考参数风格探测结果缓存：key = providerId|model，value = 生效的 ThinkingAdapter 风格。
     * 只有第一个候选被 400 拒绝、换后面候选成功后才会写入，进程重启后重新探测。
     */
    private static final ConcurrentHashMap<String, Integer> THINKING_STYLE_CACHE =
            new ConcurrentHashMap<String, Integer>();

    // 错误分类（上层按分类给多语言文案）
    public static final int ERR_NO_KEY = 0;
    public static final int ERR_AUTH = 1;
    public static final int ERR_BALANCE = 2;
    public static final int ERR_RATE_LIMIT = 3;
    public static final int ERR_BUSY = 4;
    public static final int ERR_TIMEOUT = 5;
    public static final int ERR_NETWORK = 6;
    public static final int ERR_BAD_AUDIO = 7;
    public static final int ERR_BAD_RESPONSE = 8;
    public static final int ERR_EMPTY = 9;
    public static final int ERR_UNKNOWN = 10;

    /** 带分类的 API 错误 */
    public static final class ApiException extends Exception {
        public final int kind;
        public final int httpCode;
        public final String detail;

        public ApiException(int kind, int httpCode, String detail) {
            super(kindName(kind) + (httpCode > 0 ? " HTTP " + httpCode : "")
                    + (detail == null || detail.isEmpty() ? "" : ": " + detail));
            this.kind = kind;
            this.httpCode = httpCode;
            this.detail = detail == null ? "" : detail;
        }

        public ApiException(int kind, String detail) {
            this(kind, 0, detail);
        }
    }

    public static String kindName(int kind) {
        switch (kind) {
            case ERR_NO_KEY: return "NO_KEY";
            case ERR_AUTH: return "AUTH";
            case ERR_BALANCE: return "BALANCE";
            case ERR_RATE_LIMIT: return "RATE_LIMIT";
            case ERR_BUSY: return "BUSY";
            case ERR_TIMEOUT: return "TIMEOUT";
            case ERR_NETWORK: return "NETWORK";
            case ERR_BAD_AUDIO: return "BAD_AUDIO";
            case ERR_BAD_RESPONSE: return "BAD_RESPONSE";
            case ERR_EMPTY: return "EMPTY";
            default: return "UNKNOWN";
        }
    }

    private DeepSeekClient() {
    }

    // ==================== ASR ====================

    /**
     * 上传一段 WAV，返回识别文本（非空）。
     */
    public static String transcribe(TranslateProvider p, String baseUrl, String model,
                                    String apiKey, byte[] wav) throws ApiException {
        return transcribe(p, baseUrl, model, apiKey, wav, false);
    }

    /**
     * @param allowEmpty true 时允许返回空文本（用于「测试连接」发静音样本）
     */
    public static String transcribe(TranslateProvider p, String baseUrl, String model,
                                    String apiKey, byte[] wav, boolean allowEmpty) throws ApiException {
        String key = requireKey(apiKey);
        if (wav == null || wav.length <= 44) {
            throw new ApiException(ERR_BAD_AUDIO, "empty wav");
        }
        if (p == null) p = TranslateProvider.DEFAULT_ASR;
        String base = normalizeBase(baseUrl);
        if (base.isEmpty()) {
            throw new ApiException(ERR_BAD_RESPONSE, "base url missing");
        }
        if (p.protocol == TranslateProvider.PROTO_AZURE_SPEECH) {
            return transcribeAzureSpeech(base, model, key, wav, allowEmpty);
        }

        boolean deepseek = p.protocol == TranslateProvider.PROTO_DEEPSEEK_ASR;
        if (!deepseek && (model == null || model.trim().isEmpty())) {
            throw new ApiException(ERR_BAD_RESPONSE, "model missing");
        }
        String url = base + (deepseek ? "/tools/asr" : "/audio/transcriptions");

        String boundary = "----VRCDIBoundary" + System.currentTimeMillis();
        ByteArrayOutputStream multipart = new ByteArrayOutputStream();
        try {
            if (!deepseek) {
                writeTextPart(multipart, boundary, "model", model.trim());
            }
            multipart.write(("--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n"
                    + "Content-Type: audio/wav\r\n\r\n").getBytes(UTF8));
            multipart.write(wav);
            multipart.write(("\r\n--" + boundary + "--\r\n").getBytes(UTF8));
        } catch (IOException e) {
            throw new ApiException(ERR_UNKNOWN, "build multipart: " + e.getMessage());
        }
        byte[] payload = multipart.toByteArray();

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Authorization", "Bearer " + key);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            conn.setFixedLengthStreamingMode(payload.length);

            OutputStream out = conn.getOutputStream();
            out.write(payload);
            out.flush();
            out.close();

            int code = conn.getResponseCode();
            String body = readBody(conn, code);
            if (code != HttpURLConnection.HTTP_OK) {
                throw httpError(code, body, true);
            }
            try {
                JSONObject json = new JSONObject(body);
                String text = json.optString("text", "").trim();
                if (text.isEmpty()) {
                    if (allowEmpty) return "";
                    throw new ApiException(ERR_EMPTY, "empty transcript");
                }
                return text;
            } catch (JSONException e) {
                throw new ApiException(ERR_BAD_RESPONSE, "asr json: " + trimDetail(body));
            }
        } catch (ApiException e) {
            throw e;
        } catch (SocketTimeoutException e) {
            throw new ApiException(ERR_TIMEOUT, "asr timeout");
        } catch (IOException e) {
            throw new ApiException(ERR_NETWORK, e.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(e.getMessage())));
        } catch (Throwable t) {
            throw new ApiException(ERR_UNKNOWN, t.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(t.getMessage())));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void writeTextPart(ByteArrayOutputStream out, String boundary,
                                      String name, String value) throws IOException {
        out.write(("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n").getBytes(UTF8));
    }

    // ==================== 翻译 ====================

    /**
     * 把 text 从 srcCode 翻译到 dstCode。
     *
     * @param srcCode "auto" 或 zh/en/ja/ko/ru
     * @param dstCode zh/en/ja/ko/ru
     * @param forward true = 自己说的话（正向，送往 Chatbox）；false = 游戏外放拾音（反向，给自己看）
     */
    public static String translate(TranslateProvider p, String baseUrl, String model,
                                   String apiKey, String text,
                                   String srcCode, String dstCode, boolean forward) throws ApiException {
        return translate(p, baseUrl, model, apiKey, text, srcCode, dstCode, forward,
                false, null, null);
    }

    /**
     * 带思考模式与自定义提示词的重载。
     *
     * @param thinkingEnabled 是否开启思考模式（默认关）。只对支持思考的服务商（DeepSeek / 自定义 OpenAI 兼容）生效
     * @param thinkingEffort  思考强度 low / high / max（null 或非法值按 high）
     * @param customPrompt    自定义系统提示词；空或 null 用内置默认提示词。支持 {source} / {target} 占位符
     */
    public static String translate(TranslateProvider p, String baseUrl, String model,
                                   String apiKey, String text,
                                   String srcCode, String dstCode, boolean forward,
                                   boolean thinkingEnabled, String thinkingEffort,
                                   String customPrompt) throws ApiException {
        if (text == null || text.trim().isEmpty()) {
            throw new ApiException(ERR_EMPTY, "empty input");
        }
        if (p == null) p = TranslateProvider.DEFAULT_MT;
        switch (p.protocol) {
            case TranslateProvider.PROTO_DEEPL:
                return translateDeepl(p, baseUrl, requireKey(apiKey), text, srcCode, dstCode);
            case TranslateProvider.PROTO_MS_EDGE_FREE:
                return translateEdgeFree(baseUrl, text, srcCode, dstCode);
            case TranslateProvider.PROTO_MYMEMORY:
                return translateMyMemory(baseUrl, apiKey, text, srcCode, dstCode);
            case TranslateProvider.PROTO_AZURE_TRANSLATOR:
                return translateAzure(requireKey(apiKey), baseUrl, text, srcCode, dstCode);
            case TranslateProvider.PROTO_BAIDU:
                return translateBaidu(requireKey(apiKey), baseUrl, text, srcCode, dstCode);
            default:
                return translateChat(p, baseUrl, model, requireKey(apiKey), text, srcCode, dstCode, forward,
                        thinkingEnabled, thinkingEffort, customPrompt);
        }
    }

    /**
     * OpenAI Chat Completions 协议：按「服务商 + 模型」自动选思考参数风格。
     * 静态判断的主选在第一个；如果服务端返回 400 参数错误（例如不认识 thinking 字段），
     * 自动换候选列表里的下一种并记住（进程内），下次直接命中。
     */
    private static String translateChat(TranslateProvider p, String baseUrl, String model,
                                        String key, String text,
                                        String srcCode, String dstCode, boolean forward,
                                        boolean thinkingEnabled, String thinkingEffort,
                                        String customPrompt) throws ApiException {
        String base = normalizeBase(baseUrl);
        if (base.isEmpty()) {
            throw new ApiException(ERR_BAD_RESPONSE, "base url missing");
        }
        final String useModel = model == null ? "" : model.trim();
        String finalModel = useModel.isEmpty() ? p.model : useModel;
        if (finalModel == null || finalModel.isEmpty()) {
            throw new ApiException(ERR_BAD_RESPONSE, "model missing");
        }
        final String modelId = finalModel;
        final String url = base + "/chat/completions";
        final String system = buildSystemPrompt(srcCode, dstCode, forward, customPrompt);

        List<Integer> candidates = ThinkingAdapter.candidates(p, modelId);
        String cacheKey = p.id + "|" + modelId;
        Integer learned = THINKING_STYLE_CACHE.get(cacheKey);
        int firstStyle = candidates.isEmpty() ? ThinkingAdapter.STYLE_NONE : candidates.get(0);
        if (learned != null && candidates.size() > 1 && !learned.equals(firstStyle)) {
            List<Integer> reordered = new ArrayList<Integer>(candidates.size());
            reordered.add(learned);
            for (Integer s : candidates) {
                if (!s.equals(learned)) reordered.add(s);
            }
            candidates = reordered;
        }
        if (candidates.isEmpty()) candidates.add(ThinkingAdapter.STYLE_NONE);

        ApiException lastError = null;
        for (int i = 0; i < candidates.size(); i++) {
            final int style = candidates.get(i);
            final boolean last = (i == candidates.size() - 1);
            final boolean slow = thinkingEnabled && style != ThinkingAdapter.STYLE_NONE;
            try {
                JSONObject reqBody;
                try {
                    reqBody = buildChatBody(modelId, system, text.trim(), thinkingEnabled, thinkingEffort, style);
                } catch (JSONException je) {
                    throw new ApiException(ERR_UNKNOWN, "build request: " + je.getMessage());
                }
                String respBody = postChat(url, key, p, reqBody, slow);
                if (!Integer.valueOf(style).equals(Integer.valueOf(candidates.get(0)))) {
                    THINKING_STYLE_CACHE.put(cacheKey, Integer.valueOf(style));
                }
                try {
                    JSONObject json = new JSONObject(respBody);
                    JSONArray choices = json.optJSONArray("choices");
                    if (choices == null || choices.length() == 0) {
                        throw new ApiException(ERR_BAD_RESPONSE, "no choices");
                    }
                    JSONObject message = choices.getJSONObject(0).optJSONObject("message");
                    String content = message == null ? "" : message.optString("content", "");
                    String cleaned = cleanTranslation(content);
                    if (cleaned.isEmpty()) {
                        throw new ApiException(ERR_EMPTY, "empty translation");
                    }
                    return cleaned;
                } catch (JSONException e) {
                    throw new ApiException(ERR_BAD_RESPONSE, "chat json: " + trimDetail(respBody));
                }
            } catch (ApiException e) {
                lastError = e;
                boolean paramError = (e.httpCode == 400 || e.httpCode == 422)
                        && looksLikeUnsupportedParam(e.detail);
                if (!last && paramError) {
                    // 这个字段服务端不认，换下一种风格重试（会记住成功的那一种）
                    continue;
                }
                throw e;
            }
        }
        throw lastError != null ? lastError : new ApiException(ERR_UNKNOWN, "translate failed");
    }

    /** 构造请求体（含按风格生成的思考字段） */
    static JSONObject buildChatBody(String modelId, String system, String text,
                                    boolean thinkingEnabled, String thinkingEffort, int style)
            throws JSONException {
        JSONObject body = new JSONObject();
        body.put("model", modelId);
        ThinkingAdapter.Patch patch = ThinkingAdapter.patch(style, thinkingEnabled, thinkingEffort);
        if (patch.thinkingType != null) {
            JSONObject thinkingObj = new JSONObject();
            thinkingObj.put("type", patch.thinkingType);
            body.put("thinking", thinkingObj);
        }
        if (patch.enableThinking != null) body.put("enable_thinking", patch.enableThinking.booleanValue());
        if (patch.reasoningEffort != null) body.put("reasoning_effort", patch.reasoningEffort);
        body.put("stream", false);
        // Kimi K3 / OpenAI 推理系等模型对 temperature 有固定要求，传了会 400，直接不传用模型默认值
        if (!ThinkingAdapter.omitTemperature(modelId)) body.put("temperature", 0.2);

        JSONArray messages = new JSONArray();
        JSONObject sys = new JSONObject();
        sys.put("role", "system");
        sys.put("content", system);
        messages.put(sys);
        JSONObject user = new JSONObject();
        user.put("role", "user");
        user.put("content", text);
        messages.put(user);
        body.put("messages", messages);
        return body;
    }

    /** 发一次 POST /chat/completions，非 200 抛 ApiException（带 httpCode 与响应详情） */
    private static String postChat(String url, String key, TranslateProvider p,
                                   JSONObject body, boolean longTimeout) throws ApiException {
        HttpURLConnection conn = null;
        byte[] payload = body.toString().getBytes(UTF8);
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(longTimeout ? READ_TIMEOUT_THINKING_MS : READ_TIMEOUT_MS);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Authorization", "Bearer " + key);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", USER_AGENT);
            // OpenCode Go 网关要求客户端带稳定会话 ID，便于路由与提示词缓存
            if (p != null && "opencode".equals(p.keyId)) {
                conn.setRequestProperty("x-opencode-session", OPENCODE_SESSION);
            }
            conn.setFixedLengthStreamingMode(payload.length);
            OutputStream out = conn.getOutputStream();
            out.write(payload);
            out.flush();
            out.close();

            int code = conn.getResponseCode();
            String respBody = readBody(conn, code);
            if (code != HttpURLConnection.HTTP_OK) {
                throw httpError(code, respBody, false);
            }
            return respBody;
        } catch (ApiException e) {
            throw e;
        } catch (SocketTimeoutException e) {
            throw new ApiException(ERR_TIMEOUT, "translate timeout");
        } catch (IOException e) {
            throw new ApiException(ERR_NETWORK, e.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(e.getMessage())));
        } catch (Throwable t) {
            throw new ApiException(ERR_UNKNOWN, t.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(t.getMessage())));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 400 响应是否属于“不认识某个思考参数/取值”的情况（命中才值得换下一种风格重试） */
    static boolean looksLikeUnsupportedParam(String detail) {
        if (detail == null || detail.isEmpty()) return false;
        String d = detail.toLowerCase(Locale.US);
        return d.contains("thinking") || d.contains("reasoning") || d.contains("enable_thinking")
                || d.contains("invalid parameter") || d.contains("invalid_param")
                || d.contains("invalid value") || d.contains("unknown field")
                || d.contains("extra fields") || d.contains("unrecognized")
                || d.contains("unsupported") || d.contains("not support")
                || d.contains("参数") || d.contains("不支持");
    }

    /**
     * 获取服务商可用模型 ID 列表（GET {base}/models），用于设置页模型下拉的「刷新列表」。
     * 兼容 OpenAI 风格 {"data":[{"id":"..."}]}、字符串数组与 {"models":[...]}；阻塞，子线程调用。
     */
    public static List<String> listModels(TranslateProvider p, String baseUrl, String apiKey) throws ApiException {
        if (p == null) p = TranslateProvider.DEFAULT_MT;
        String base = normalizeBase(baseUrl);
        if (base.isEmpty()) throw new ApiException(ERR_BAD_RESPONSE, "base url missing");
        String key = apiKey == null ? "" : apiKey.trim();
        if (key.isEmpty() && !p.keyOptional) throw new ApiException(ERR_NO_KEY, "no key");
        String url = base + "/models";
        HttpURLConnection conn = null;
        String respBody = "";
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            conn.setUseCaches(false);
            if (!key.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + key);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", USER_AGENT);
            if ("opencode".equals(p.keyId)) conn.setRequestProperty("x-opencode-session", OPENCODE_SESSION);

            int code = conn.getResponseCode();
            respBody = readBody(conn, code);
            if (code != HttpURLConnection.HTTP_OK) throw httpError(code, respBody, false);
            JSONObject json = new JSONObject(respBody);
            JSONArray data = json.optJSONArray("data");
            if (data == null) data = json.optJSONArray("models");
            LinkedHashSet<String> ids = new LinkedHashSet<String>();
            if (data != null) {
                for (int i = 0; i < data.length(); i++) {
                    Object item = data.opt(i);
                    String id = null;
                    if (item instanceof JSONObject) {
                        JSONObject m = (JSONObject) item;
                        id = m.optString("id", "");
                        if (id == null || id.trim().isEmpty()) id = m.optString("model", "");
                        if (id == null || id.trim().isEmpty()) id = m.optString("name", "");
                    } else if (item instanceof String) {
                        id = (String) item;
                    }
                    if (id != null && !id.trim().isEmpty()) ids.add(id.trim());
                }
            }
            return new ArrayList<String>(ids);
        } catch (ApiException e) {
            throw e;
        } catch (SocketTimeoutException e) {
            throw new ApiException(ERR_TIMEOUT, "models timeout");
        } catch (IOException e) {
            throw new ApiException(ERR_NETWORK, e.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(e.getMessage())));
        } catch (JSONException e) {
            throw new ApiException(ERR_BAD_RESPONSE, "models json: " + trimDetail(respBody));
        } catch (Throwable t) {
            throw new ApiException(ERR_UNKNOWN, t.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(t.getMessage())));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** DeepL 专有协议（免费 Key 以 :fx 结尾，走 api-free.deepl.com） */
    private static String translateDeepl(TranslateProvider p, String baseUrl, String key,
                                         String text, String srcCode, String dstCode) throws ApiException {
        String base = normalizeBase(baseUrl);
        if (base.isEmpty()) {
            base = key.endsWith(":fx") ? "https://api-free.deepl.com" : "https://api.deepl.com";
        } else if ("https://api.deepl.com".equals(base) && key.endsWith(":fx")) {
            base = "https://api-free.deepl.com";
        }
        String url = base + "/v2/translate";
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Authorization", "DeepL-Auth-Key " + key);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", USER_AGENT);

            JSONObject body = new JSONObject();
            JSONArray texts = new JSONArray();
            texts.put(text.trim());
            body.put("text", texts);
            body.put("target_lang", deeplTarget(dstCode));
            String srcLang = deeplSource(srcCode);
            if (!srcLang.isEmpty()) body.put("source_lang", srcLang);
            byte[] payload = body.toString().getBytes(UTF8);
            conn.setFixedLengthStreamingMode(payload.length);
            OutputStream out = conn.getOutputStream();
            out.write(payload);
            out.flush();
            out.close();

            int code = conn.getResponseCode();
            String respBody = readBody(conn, code);
            if (code != HttpURLConnection.HTTP_OK) {
                throw httpError(code, respBody, false);
            }
            try {
                JSONObject json = new JSONObject(respBody);
                JSONArray translations = json.optJSONArray("translations");
                if (translations == null || translations.length() == 0) {
                    throw new ApiException(ERR_BAD_RESPONSE, "no translations");
                }
                String translated = translations.getJSONObject(0).optString("text", "");
                String cleaned = cleanTranslation(translated);
                if (cleaned.isEmpty()) {
                    throw new ApiException(ERR_EMPTY, "empty translation");
                }
                return cleaned;
            } catch (JSONException e) {
                throw new ApiException(ERR_BAD_RESPONSE, "deepl json: " + trimDetail(respBody));
            }
        } catch (ApiException e) {
            throw e;
        } catch (SocketTimeoutException e) {
            throw new ApiException(ERR_TIMEOUT, "deepl timeout");
        } catch (IOException e) {
            throw new ApiException(ERR_NETWORK, e.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(e.getMessage())));
        } catch (JSONException e) {
            throw new ApiException(ERR_UNKNOWN, "build request: " + e.getMessage());
        } catch (Throwable t) {
            throw new ApiException(ERR_UNKNOWN, t.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(t.getMessage())));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String deeplTarget(String dstCode) {
        if ("zh".equals(dstCode)) return "ZH-HANS";
        if ("en".equals(dstCode)) return "EN-US";
        if ("ja".equals(dstCode)) return "JA";
        if ("ko".equals(dstCode)) return "KO";
        if ("ru".equals(dstCode)) return "RU";
        return "EN-US";
    }

    private static String deeplSource(String srcCode) {
        if (srcCode == null || srcCode.isEmpty() || "auto".equals(srcCode)) return "";
        if ("zh".equals(srcCode)) return "ZH";
        if ("en".equals(srcCode)) return "EN";
        if ("ja".equals(srcCode)) return "JA";
        if ("ko".equals(srcCode)) return "KO";
        if ("ru".equals(srcCode)) return "RU";
        return "";
    }

    // ==================== 免费 / 其他专有协议 ====================

    /** 微软 Edge 网页翻译免费接口（免 Key，非官方，随时可能变化；2026-12-26 实测可用） */
    private static String translateEdgeFree(String baseUrl, String text,
                                            String srcCode, String dstCode) throws ApiException {
        String base = normalizeBase(baseUrl);
        if (base.isEmpty()) base = "https://edge.microsoft.com";
        StringBuilder url = new StringBuilder(base).append("/translate/translatetext?");
        String from = edgeLang(srcCode, true);
        if (!from.isEmpty()) url.append("from=").append(from).append("&");
        url.append("to=").append(edgeLang(dstCode, false));

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url.toString()).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", USER_AGENT);

            JSONArray req = new JSONArray();
            req.put(text.trim());
            byte[] payload = req.toString().getBytes(UTF8);
            conn.setFixedLengthStreamingMode(payload.length);
            OutputStream out = conn.getOutputStream();
            out.write(payload);
            out.flush();
            out.close();

            int code = conn.getResponseCode();
            String respBody = readBody(conn, code);
            if (code != HttpURLConnection.HTTP_OK) throw httpError(code, respBody, false);
            try {
                JSONArray arr = new JSONArray(respBody);
                JSONArray trans = arr.getJSONObject(0).getJSONArray("translations");
                String raw = trans.getJSONObject(0).optString("text", "");
                String cleaned = cleanTranslation(raw);
                if (cleaned.isEmpty()) throw new ApiException(ERR_EMPTY, "edge translate empty");
                return cleaned;
            } catch (JSONException e) {
                throw new ApiException(ERR_BAD_RESPONSE, "edge json: " + trimDetail(respBody));
            }
        } catch (ApiException e) {
            throw e;
        } catch (SocketTimeoutException e) {
            throw new ApiException(ERR_TIMEOUT, "edge timeout");
        } catch (IOException e) {
            throw new ApiException(ERR_NETWORK, e.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(e.getMessage())));
        } catch (Throwable t) {
            throw new ApiException(ERR_UNKNOWN, t.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(t.getMessage())));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String edgeLang(String code, boolean source) {
        if (code == null || code.isEmpty()) return source ? "" : "en";
        if ("auto".equals(code)) return source ? "" : "en";
        if ("zh".equals(code)) return "zh-Hans";
        if ("en".equals(code)) return "en";
        if ("ja".equals(code)) return "ja";
        if ("ko".equals(code)) return "ko";
        if ("ru".equals(code)) return "ru";
        return source ? "" : "en";
    }

    /**
     * MyMemory 翻译记忆 API（免 Key）。匿名每天 5000 字符；Key 字段填邮箱（de 参数）可到 50000 字符/天。
     * 2026-12-26 实测可用。
     */
    private static String translateMyMemory(String baseUrl, String email, String text,
                                            String srcCode, String dstCode) throws ApiException {
        String base = normalizeBase(baseUrl);
        if (base.isEmpty()) base = "https://api.mymemory.translated.net";
        String q = truncateUtf8(text.trim(), 480);
        String pair = myMemoryLang(srcCode, true) + "|" + myMemoryLang(dstCode, false);
        StringBuilder url = new StringBuilder(base)
                .append("/get?q=").append(urlEncode(q))
                .append("&langpair=").append(urlEncode(pair));
        String mail = email == null ? "" : email.trim();
        if (mail.contains("@")) url.append("&de=").append(urlEncode(mail));

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url.toString()).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", USER_AGENT);
            int code = conn.getResponseCode();
            String respBody = readBody(conn, code);
            if (code != HttpURLConnection.HTTP_OK) throw httpError(code, respBody, false);
            try {
                JSONObject json = new JSONObject(respBody);
                JSONObject data = json.optJSONObject("responseData");
                String translated = data == null ? "" : data.optString("translatedText", "");
                int status = json.optInt("responseStatus", 200);
                String upper = translated.toUpperCase(Locale.US);
                if (upper.contains("MYMEMORY WARNING") || status == 429 || json.optBoolean("quotaFinished", false)) {
                    throw new ApiException(ERR_RATE_LIMIT, "mymemory daily limit: " + trimDetail(translated));
                }
                if (status != 200) {
                    throw new ApiException(ERR_BAD_RESPONSE, "mymemory status " + status + ": " + trimDetail(respBody));
                }
                String cleaned = cleanTranslation(translated);
                if (cleaned.isEmpty()) throw new ApiException(ERR_EMPTY, "mymemory empty");
                return cleaned;
            } catch (JSONException e) {
                throw new ApiException(ERR_BAD_RESPONSE, "mymemory json: " + trimDetail(respBody));
            }
        } catch (ApiException e) {
            throw e;
        } catch (SocketTimeoutException e) {
            throw new ApiException(ERR_TIMEOUT, "mymemory timeout");
        } catch (IOException e) {
            throw new ApiException(ERR_NETWORK, e.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(e.getMessage())));
        } catch (Throwable t) {
            throw new ApiException(ERR_UNKNOWN, t.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(t.getMessage())));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String myMemoryLang(String code, boolean source) {
        if (code == null || code.isEmpty()) return source ? "Autodetect" : "en";
        if ("auto".equals(code)) return source ? "Autodetect" : "en";
        if ("zh".equals(code)) return "zh-CN";
        if ("en".equals(code)) return "en";
        if ("ja".equals(code)) return "ja";
        if ("ko".equals(code)) return "ko";
        if ("ru".equals(code)) return "ru";
        return source ? "Autodetect" : "en";
    }

    /** 微软 Azure 翻译 F0（每月 200 万字符免费）。Key 字段格式：region:key */
    private static String translateAzure(String compositeKey, String baseUrl, String text,
                                         String srcCode, String dstCode) throws ApiException {
        String[] cred = parseCompositeKey(compositeKey, "region:key");
        String region = cred[0];
        String key = cred[1];
        String base = normalizeBase(baseUrl);
        if (base.isEmpty()) base = "https://api.cognitive.microsofttranslator.com";
        StringBuilder url = new StringBuilder(base)
                .append("/translate?api-version=3.0&to=").append(azureLang(dstCode));
        String from = azureLang(srcCode);
        if (!from.isEmpty()) url.append("&from=").append(from);

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url.toString()).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Ocp-Apim-Subscription-Key", key);
            conn.setRequestProperty("Ocp-Apim-Subscription-Region", region);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", USER_AGENT);

            JSONObject item = new JSONObject();
            item.put("Text", text.trim());
            JSONArray req = new JSONArray();
            req.put(item);
            byte[] payload = req.toString().getBytes(UTF8);
            conn.setFixedLengthStreamingMode(payload.length);
            OutputStream out = conn.getOutputStream();
            out.write(payload);
            out.flush();
            out.close();

            int code = conn.getResponseCode();
            String respBody = readBody(conn, code);
            if (code != HttpURLConnection.HTTP_OK) throw httpError(code, respBody, false);
            try {
                JSONArray arr = new JSONArray(respBody);
                JSONArray trans = arr.getJSONObject(0).getJSONArray("translations");
                String raw = trans.getJSONObject(0).optString("text", "");
                String cleaned = cleanTranslation(raw);
                if (cleaned.isEmpty()) throw new ApiException(ERR_EMPTY, "azure translate empty");
                return cleaned;
            } catch (JSONException e) {
                throw new ApiException(ERR_BAD_RESPONSE, "azure json: " + trimDetail(respBody));
            }
        } catch (ApiException e) {
            throw e;
        } catch (SocketTimeoutException e) {
            throw new ApiException(ERR_TIMEOUT, "azure timeout");
        } catch (IOException e) {
            throw new ApiException(ERR_NETWORK, e.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(e.getMessage())));
        } catch (JSONException e) {
            throw new ApiException(ERR_UNKNOWN, "build request: " + e.getMessage());
        } catch (Throwable t) {
            throw new ApiException(ERR_UNKNOWN, t.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(t.getMessage())));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String azureLang(String code) {
        if (code == null || code.isEmpty() || "auto".equals(code)) return "";
        if ("zh".equals(code)) return "zh-Hans";
        if ("en".equals(code)) return "en";
        if ("ja".equals(code)) return "ja";
        if ("ko".equals(code)) return "ko";
        if ("ru".equals(code)) return "ru";
        return "";
    }

    /** 百度翻译开放平台（标准版 5 万字符/月，个人认证 100 万/月）。Key 字段格式：appid:secret */
    private static String translateBaidu(String compositeKey, String baseUrl, String text,
                                         String srcCode, String dstCode) throws ApiException {
        String[] cred = parseCompositeKey(compositeKey, "appid:secret");
        String appid = cred[0];
        String secret = cred[1];
        String base = normalizeBase(baseUrl);
        if (base.isEmpty()) base = "https://fanyi-api.baidu.com";
        String url = base + "/api/trans/vip/translate";
        String q = text.trim();
        String salt = String.valueOf(System.currentTimeMillis());
        String sign = md5Hex(appid + q + salt + secret);
        String form = "q=" + urlEncode(q)
                + "&from=" + baiduLang(srcCode, true)
                + "&to=" + baiduLang(dstCode, false)
                + "&appid=" + urlEncode(appid)
                + "&salt=" + salt
                + "&sign=" + sign;

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", USER_AGENT);
            byte[] payload = form.getBytes(UTF8);
            conn.setFixedLengthStreamingMode(payload.length);
            OutputStream out = conn.getOutputStream();
            out.write(payload);
            out.flush();
            out.close();

            int code = conn.getResponseCode();
            String respBody = readBody(conn, code);
            if (code != HttpURLConnection.HTTP_OK) throw httpError(code, respBody, false);
            try {
                JSONObject json = new JSONObject(respBody);
                String errorCode = json.optString("error_code", "");
                if (!errorCode.isEmpty() && !"0".equals(errorCode)) {
                    throw new ApiException(baiduErrorKind(errorCode),
                            "baidu " + errorCode + ": " + json.optString("error_msg", ""));
                }
                JSONArray res = json.optJSONArray("trans_result");
                if (res == null || res.length() == 0) {
                    throw new ApiException(ERR_BAD_RESPONSE, "baidu no trans_result: " + trimDetail(respBody));
                }
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < res.length(); i++) {
                    if (i > 0) sb.append(' ');
                    sb.append(res.getJSONObject(i).optString("dst", ""));
                }
                String cleaned = cleanTranslation(sb.toString());
                if (cleaned.isEmpty()) throw new ApiException(ERR_EMPTY, "baidu empty");
                return cleaned;
            } catch (JSONException e) {
                throw new ApiException(ERR_BAD_RESPONSE, "baidu json: " + trimDetail(respBody));
            }
        } catch (ApiException e) {
            throw e;
        } catch (SocketTimeoutException e) {
            throw new ApiException(ERR_TIMEOUT, "baidu timeout");
        } catch (IOException e) {
            throw new ApiException(ERR_NETWORK, e.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(e.getMessage())));
        } catch (Throwable t) {
            throw new ApiException(ERR_UNKNOWN, t.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(t.getMessage())));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String baiduLang(String code, boolean source) {
        if (code == null || code.isEmpty()) return source ? "auto" : "en";
        if ("auto".equals(code)) return source ? "auto" : "en";
        if ("zh".equals(code)) return "zh";
        if ("en".equals(code)) return "en";
        if ("ja".equals(code)) return "jp";
        if ("ko".equals(code)) return "kor";
        if ("ru".equals(code)) return "ru";
        return source ? "auto" : "en";
    }

    private static int baiduErrorKind(String errorCode) {
        if ("52001".equals(errorCode)) return ERR_TIMEOUT;
        if ("52002".equals(errorCode)) return ERR_UNKNOWN;
        if ("52003".equals(errorCode) || "54001".equals(errorCode) || "58000".equals(errorCode)
                || "58001".equals(errorCode) || "58002".equals(errorCode) || "90107".equals(errorCode)) {
            return ERR_AUTH;
        }
        if ("54003".equals(errorCode) || "54005".equals(errorCode)) return ERR_RATE_LIMIT;
        if ("54004".equals(errorCode)) return ERR_BALANCE;
        return ERR_BAD_RESPONSE;
    }

    /** 微软 Azure 语音识别（F0 每月 5 小时免费）。Key 格式 region:key；language 由调用方传入（默认 zh-CN） */
    private static String transcribeAzureSpeech(String baseUrl, String language, String compositeKey,
                                                byte[] wav, boolean allowEmpty) throws ApiException {
        String[] cred = parseCompositeKey(compositeKey, "region:key");
        String region = cred[0];
        String key = cred[1];
        String lang = language == null ? "" : language.trim();
        if (lang.isEmpty()) lang = "zh-CN";
        String base = normalizeBase(baseUrl);
        if (base.isEmpty()) base = "https://{region}.stt.speech.microsoft.com";
        base = base.replace("{region}", region);
        String url = base + "/speech/recognition/conversation/cognitiveservices/v1?language="
                + urlEncode(lang) + "&format=simple";

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Ocp-Apim-Subscription-Key", key);
            conn.setRequestProperty("Content-Type", "audio/wav; codecs=audio/pcm; samplerate=16000");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setFixedLengthStreamingMode(wav.length);
            OutputStream out = conn.getOutputStream();
            out.write(wav);
            out.flush();
            out.close();

            int code = conn.getResponseCode();
            String respBody = readBody(conn, code);
            if (code != HttpURLConnection.HTTP_OK) throw httpError(code, respBody, true);
            try {
                JSONObject json = new JSONObject(respBody);
                String status = json.optString("RecognitionStatus", "");
                String text = json.optString("DisplayText", "").trim();
                if ("Success".equals(status) && !text.isEmpty()) return text;
                if (allowEmpty) return "";
                if ("Success".equals(status) || "NoMatch".equals(status) || "InitialSilenceTimeout".equals(status)
                        || "BabbleTimeout".equals(status) || "SilenceTimeout".equals(status) || status.isEmpty()) {
                    throw new ApiException(ERR_EMPTY, "azure speech " + status);
                }
                throw new ApiException(ERR_BAD_RESPONSE, "azure speech status " + status + ": " + trimDetail(respBody));
            } catch (JSONException e) {
                throw new ApiException(ERR_BAD_RESPONSE, "azure speech json: " + trimDetail(respBody));
            }
        } catch (ApiException e) {
            throw e;
        } catch (SocketTimeoutException e) {
            throw new ApiException(ERR_TIMEOUT, "azure speech timeout");
        } catch (IOException e) {
            throw new ApiException(ERR_NETWORK, e.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(e.getMessage())));
        } catch (Throwable t) {
            throw new ApiException(ERR_UNKNOWN, t.getClass().getSimpleName() + ": " + trimDetail(String.valueOf(t.getMessage())));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String urlEncode(String s) throws ApiException {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            throw new ApiException(ERR_UNKNOWN, "url encode: " + e.getMessage());
        }
    }

    private static String[] parseCompositeKey(String composite, String format) throws ApiException {
        String s = composite == null ? "" : composite.trim();
        int idx = s.indexOf(':');
        if (idx <= 0 || idx >= s.length() - 1) {
            throw new ApiException(ERR_NO_KEY, "key format should be " + format);
        }
        return new String[]{s.substring(0, idx).trim(), s.substring(idx + 1).trim()};
    }

    private static String md5Hex(String input) throws ApiException {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(input.getBytes(UTF8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
            return sb.toString();
        } catch (Exception e) {
            throw new ApiException(ERR_UNKNOWN, "md5 unavailable: " + e.getMessage());
        }
    }

    /** 按 UTF-8 字节上限截断（不拆码点），用于 MyMemory 单次 500 字节限制 */
    private static String truncateUtf8(String s, int maxBytes) {
        if (s == null) return "";
        if (s.getBytes(UTF8).length <= maxBytes) return s;
        StringBuilder sb = new StringBuilder();
        int used = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            int len = new String(Character.toChars(cp)).getBytes(UTF8).length;
            if (used + len > maxBytes) break;
            sb.appendCodePoint(cp);
            used += len;
            i += Character.charCount(cp);
        }
        return sb.toString();
    }

    // ==================== 连接测试 ====================

    /** 测试翻译服务商：翻一句问候语，返回结果（用于设置页「测试连接」） */
    public static String testConnection(TranslateProvider p, String baseUrl, String model, String apiKey) throws ApiException {
        return translate(p, baseUrl, model, apiKey, "你好，能听到我说话吗？", "zh", "en", true);
    }

    /**
     * 测试 ASR 服务商：上传 0.3 秒静音 WAV，只要鉴权通过、接口返回 200 即算成功。
     * 返回识别文本（静音时通常为空）。
     */
    public static String testAsr(TranslateProvider p, String baseUrl, String model, String apiKey) throws ApiException {
        return transcribe(p, baseUrl, model, apiKey, silenceWav(), true);
    }

    /** 生成 0.3s 16kHz 单声道 16-bit 静音 WAV（用于 ASR 连接测试） */
    static byte[] silenceWav() {
        int sampleRate = 16000;
        int samples = sampleRate * 3 / 10;
        int dataLen = samples * 2;
        byte[] wav = new byte[44 + dataLen];
        wav[0] = 'R'; wav[1] = 'I'; wav[2] = 'F'; wav[3] = 'F';
        putIntLE(wav, 4, 36 + dataLen);
        wav[8] = 'W'; wav[9] = 'A'; wav[10] = 'V'; wav[11] = 'E';
        wav[12] = 'f'; wav[13] = 'm'; wav[14] = 't'; wav[15] = ' ';
        putIntLE(wav, 16, 16);
        putShortLE(wav, 20, 1);
        putShortLE(wav, 22, 1);
        putIntLE(wav, 24, sampleRate);
        putIntLE(wav, 28, sampleRate * 2);
        putShortLE(wav, 32, 2);
        putShortLE(wav, 34, 16);
        wav[36] = 'd'; wav[37] = 'a'; wav[38] = 't'; wav[39] = 'a';
        putIntLE(wav, 40, dataLen);
        return wav;
    }

    private static void putIntLE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static void putShortLE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
    }

    // ==================== 提示词与后处理 ====================

    /** 自定义提示词里的占位符：{source} 源语言名，{target} 目标语言名 */
    public static final String PROMPT_SOURCE_PLACEHOLDER = "{source}";
    public static final String PROMPT_TARGET_PLACEHOLDER = "{target}";

    /**
     * 内置正向提示词（我说的话 → 外语，发到 Chatbox）。
     * 这是用真实 DeepSeek API 多轮实测挑出来的版本：口语化、网络梗意译、容忍语音识别错字、限一行 110 字符。
     * 设置页会把这段原文展示给用户直接改；改完存为自定义提示词。
     */
    public static final String DEFAULT_FORWARD_PROMPT =
            "You are the live interpreter for a VRChat player chatting with players from around the world. "
                    + "Translate the player's message into {target} for the in-game chatbox.\n\n"
                    + "About the input:\n"
                    + "- It is speech-to-text of casual spoken chat. It may contain homophone errors, wrong characters, missing punctuation or dropped words. "
                    + "Translate what the speaker clearly meant, not the broken characters.\n"
                    + "- If the message is already in {target}, just fix obvious capitalization and punctuation, or leave it as is. "
                    + "Never answer the message or continue the conversation.\n\n"
                    + "How to translate:\n"
                    + "- Write like a native {target} player in a game lobby: casual, natural, contractions, no textbook grammar.\n"
                    + "- Match the speaker's tone and intent - jokes, teasing, sarcasm, annoyance, excitement. Sarcasm must still sound sarcastic in {target}.\n"
                    + "- Turn slang, memes and gaming expressions into the closest natural {target} equivalent "
                    + "(e.g. 笑死我了 -> lmao, 破防了 -> I'm tilted, 卡关 -> stuck on a level, 社恐 -> socially awkward, 下饭 -> trash). "
                    + "Never translate slang literally.\n"
                    + "- Do not add anything that is not in the original: no extra laughter, no extra particles, no emoji, no commentary.\n"
                    + "- Keep usernames, game titles, world names, acronyms (VRC, PC, FPS, Discord...) and English words the speaker used unchanged.\n\n"
                    + "Output rules:\n"
                    + "- Output only the translated text, in first person, as the player speaking.\n"
                    + "- One single line, under 110 characters so it fits VRChat's chatbox. If it is too long, say it tighter rather than dropping the meaning.\n"
                    + "- No quotes, no notes, no prefixes, no emoji.";

    /** 内置反向提示词（游戏里别人的语音 → 我的语言，显示在手机悬浮窗） */
    public static final String DEFAULT_REVERSE_PROMPT =
            "You are the live interpreter for a Chinese VRChat player listening to other players in a game lobby. "
                    + "The input is speech-to-text of their voice chat and may contain recognition errors, slang and missing punctuation. "
                    + "Translate what they meant into {target}, the way a native {target} speaker would actually say it in a game lobby.\n\n"
                    + "How to translate:\n"
                    + "- Natural, casual spoken {target}, like young players really talk - not written or formal {target}.\n"
                    + "- Turn the speaker's slang, memes and gaming terms into the closest natural {target} equivalent "
                    + "(e.g. lmao -> 笑死, that was insane -> 太秀了, I'm lagging -> 我卡了). Never translate slang literally.\n"
                    + "- Keep usernames, game titles, world names, acronyms and English words they used unchanged.\n"
                    + "- If the input is already in {target}, just fix obvious punctuation, or leave it as is; do not answer it.\n\n"
                    + "Output rules:\n"
                    + "- Output only the translation, in first person.\n"
                    + "- One single line, under 110 characters, so the player can read it at a glance.\n"
                    + "- No quotes, no notes, no prefixes, no emoji.";

    public static String buildSystemPrompt(String srcCode, String dstCode, boolean forward) {
        return buildSystemPrompt(srcCode, dstCode, forward, "");
    }

    /**
     * 组装系统提示词：customPrompt 非空就用自定义的，否则用内置模板；两者都支持 {source} / {target} 占位符。
     */
    public static String buildSystemPrompt(String srcCode, String dstCode, boolean forward, String customPrompt) {
        String target = TranslateSettings.promptLanguageName(dstCode);
        String template = forward ? DEFAULT_FORWARD_PROMPT : DEFAULT_REVERSE_PROMPT;
        String custom = customPrompt == null ? "" : customPrompt.trim();
        if (!custom.isEmpty()) template = custom;
        return template.replace(PROMPT_TARGET_PLACEHOLDER, target)
                .replace(PROMPT_SOURCE_PLACEHOLDER, promptSourceName(srcCode));
    }

    /** {source} 占位符的取值：指定了源语言就用语言名，自动检测就说 the speaker's language */
    public static String promptSourceName(String srcCode) {
        if (srcCode == null || srcCode.isEmpty() || "auto".equals(srcCode)) return "the speaker's language";
        return TranslateSettings.promptLanguageName(srcCode);
    }

    /** 思考强度只接受 low / medium / high / max，其它值按默认 high；各平台的映射见 ThinkingAdapter */
    public static String normalizeThinkingEffort(String effort) {
        return ThinkingAdapter.normalizeEffort(effort);
    }

    /** 清掉模型偶尔带出来的引号、代码块、前缀、多余空白 */
    public static String cleanTranslation(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.startsWith("```")) {
            int firstNewline = s.indexOf('\n');
            if (firstNewline >= 0) s = s.substring(firstNewline + 1);
            int fence = s.lastIndexOf("```");
            if (fence >= 0) s = s.substring(0, fence);
            s = s.trim();
        }
        // 常见前缀，例如 "Translation: xxx" / "English: xxx"
        s = s.replaceAll("(?i)^(translation|translated text|english|chinese|japanese|korean|russian)\\s*[:：]\\s*", "");
        s = s.trim();
        // 成对引号
        if (s.length() >= 2) {
            char first = s.charAt(0);
            char last = s.charAt(s.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')
                    || (first == '“' && last == '”') || (first == '「' && last == '」')) {
                s = s.substring(1, s.length() - 1).trim();
            }
        }
        // 换行压成空格（Chatbox 由格式化器决定是否用原文+换行+译文）
        s = s.replace('\r', ' ').replace('\n', ' ');
        s = s.replaceAll("\\s+", " ").trim();
        return s;
    }

    // ==================== 内部工具 ====================

    private static String requireKey(String apiKey) throws ApiException {
        String key = apiKey == null ? "" : apiKey.trim();
        if (key.isEmpty()) throw new ApiException(ERR_NO_KEY, "api key missing");
        return key;
    }

    private static String normalizeBase(String baseUrl) {
        return TranslateProvider.normalizeBaseUrl(baseUrl);
    }

    private static String readBody(HttpURLConnection conn, int code) throws IOException {
        InputStream in = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
        if (in == null) return "";
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.size() > 256 * 1024) break; // 防御异常超大响应
            }
            return new String(out.toByteArray(), UTF8);
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static ApiException httpError(int code, String body, boolean asr) {
        String detail = trimDetail(body);
        if (code == 400) {
            String lower = body == null ? "" : body.toLowerCase(Locale.US);
            if (!asr || lower.contains("model")) {
                return new ApiException(ERR_BAD_RESPONSE, code, detail);
            }
            return new ApiException(ERR_BAD_AUDIO, code, detail);
        }
        if (code == 401 || code == 403) {
            String lower = body == null ? "" : body.toLowerCase(Locale.US);
            if (code == 403 && (lower.contains("quota") || lower.contains("out of call volume"))) {
                return new ApiException(ERR_RATE_LIMIT, code, detail);
            }
            return new ApiException(ERR_AUTH, code, detail);
        }
        if (code == 402) return new ApiException(ERR_BALANCE, code, detail);
        if (code == 429) return new ApiException(ERR_RATE_LIMIT, code, detail);
        if (code == 503) return new ApiException(ERR_BUSY, code, detail);
        if (code == 408 || code == 504) return new ApiException(ERR_TIMEOUT, code, detail);
        return new ApiException(ERR_UNKNOWN, code, detail);
    }

    private static String trimDetail(String body) {
        if (body == null) return "";
        String oneLine = body.replaceAll("\\s+", " ").trim();
        if (oneLine.length() > 240) oneLine = oneLine.substring(0, 240) + "…";
        return oneLine;
    }
}
