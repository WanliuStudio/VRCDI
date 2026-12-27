package com.vrcdevicecheck.osc.translate;

import android.content.Context;
import android.content.SharedPreferences;

import com.vrcdevicecheck.osc.R;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 语音翻译的配置与每日用量。
 *
 * 所有值都存在原有 vrcdi_settings 里（和 AppSettings 同一个文件），
 * 这样备份/清理逻辑与现有设置保持一致。API Key 只保存在本机，不上传任何服务器。
 */
public class TranslateSettings {

    private static final String PREF_NAME = "vrcdi_settings";

    private static final String KEY_ENABLED = "translate_enabled";
    private static final String KEY_TRIGGER_MODE = "translate_trigger_mode";
    private static final String KEY_SENSITIVITY = "translate_sensitivity";
    private static final String KEY_FORWARD_SRC = "translate_forward_src";
    private static final String KEY_FORWARD_DST = "translate_forward_dst";
    private static final String KEY_REVERSE_DST = "translate_reverse_dst";
    private static final String KEY_CHATBOX_FORMAT = "translate_chatbox_format";
    private static final String KEY_PAUSE_REPORT = "translate_pause_report";
    private static final String KEY_REVERSE_ON = "translate_reverse_on";
    private static final String KEY_REVERSE_CHATBOX = "translate_reverse_chatbox";
    private static final String KEY_DAILY_LIMIT = "translate_daily_limit";
    private static final String KEY_USED_DATE = "translate_used_date";
    private static final String KEY_USED_COUNT = "translate_used_count";
    private static final String KEY_OVERLAY_X = "translate_overlay_x";
    private static final String KEY_OVERLAY_Y = "translate_overlay_y";

    // 多服务商：ASR / 翻译各自选择；Key 按厂商共享（同一家只填一次）
    private static final String KEY_ASR_PROVIDER = "translate_asr_provider";
    private static final String KEY_MT_PROVIDER = "translate_mt_provider";
    private static final String PREFIX_KEY = "translate_key_";
    private static final String PREFIX_MODEL = "translate_model_";
    private static final String PREFIX_MODEL_CACHE = "translate_models_cache_";
    private static final String PREFIX_BASE = "translate_base_";
    /** 旧版只有一个 DeepSeek Key，首次启动迁移到 translate_key_deepseek */
    private static final String KEY_LEGACY_API_KEY = "translate_api_key";
    private static final String LEGACY_MIGRATED = "translate_legacy_key_migrated";

    // 输出模式与多语言、备用方案
    private static final String KEY_OUTPUT_MODE = "translate_output_mode";
    private static final String KEY_MULTI_LANGS = "translate_multi_langs";
    private static final String KEY_MT_FALLBACK = "translate_fallback_mt_on";
    private static final String KEY_ASR_FALLBACK = "translate_fallback_asr_on";

    // AI 思考模式与自定义提示词
    private static final String KEY_THINKING_ON = "translate_thinking_on";
    private static final String KEY_THINKING_EFFORT = "translate_thinking_effort";
    private static final String KEY_PROMPT_FORWARD = "translate_prompt_forward";
    private static final String KEY_PROMPT_REVERSE = "translate_prompt_reverse";

    /** 思考强度可选值（通用四档，各平台不支持的档位会自动映射，见 ThinkingAdapter），顺序即界面顺序 */
    public static final String[] THINKING_EFFORTS = ThinkingAdapter.EFFORTS;
    /** 默认思考强度（对应各平台的 high：DeepSeek/GLM/Kimi 的默认推荐档，OpenAI/Gemini 的中间偏高档） */
    public static final String DEFAULT_THINKING_EFFORT = ThinkingAdapter.DEFAULT_EFFORT;

    /** 触发方式：点按自动断句 */
    public static final int TRIGGER_AUTO = 0;
    /** 触发方式：按住说话、松手结束 */
    public static final int TRIGGER_HOLD = 1;

    /** Chatbox 格式：仅译文 */
    public static final int FORMAT_TRANSLATION_ONLY = 0;
    /** Chatbox 格式：原文 + 译文 */
    public static final int FORMAT_BILINGUAL = 1;

    /** 输出模式：仅译文 */
    public static final int MODE_TRANSLATION_ONLY = 0;
    /** 输出模式：原文 + 单目标语言（默认） */
    public static final int MODE_BILINGUAL = 1;
    /** 输出模式：原文 + 多语言（第一行原文，其后按固定顺序显示所选语言） */
    public static final int MODE_MULTILINGUAL = 2;
    /** 多语言模式可选语言，显示顺序固定为 英语 → 日语 → 韩语 → 俄语 */
    public static final String[] MULTI_LANG_CODES = {"en", "ja", "ko", "ru"};

    public static final int DEFAULT_DAILY_LIMIT = 300;

    /** 正向源语言可选值：auto 表示自动检测 */
    public static final String[] SRC_CODES = {"auto", "zh", "en", "ja", "ko", "ru"};
    /** 目标语言可选值 */
    public static final String[] DST_CODES = {"zh", "en", "ja", "ko", "ru"};

    private final SharedPreferences sp;

    public TranslateSettings(Context context) {
        this.sp = context.getApplicationContext()
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        migrateLegacyKey();
    }

    /** 旧版 DeepSeek 单 Key → 厂商 Key；只迁移一次，之后清掉旧键避免复活 */
    private void migrateLegacyKey() {
        try {
            if (sp.getBoolean(LEGACY_MIGRATED, false)) return;
            String legacy = sp.getString(KEY_LEGACY_API_KEY, "");
            legacy = legacy == null ? "" : legacy.trim();
            SharedPreferences.Editor editor = sp.edit();
            if (!legacy.isEmpty() && sp.getString(PREFIX_KEY + "deepseek", "").trim().isEmpty()) {
                editor.putString(PREFIX_KEY + "deepseek", legacy);
            }
            editor.remove(KEY_LEGACY_API_KEY);
            editor.putBoolean(LEGACY_MIGRATED, true);
            editor.apply();
        } catch (Throwable ignored) {
        }
    }

    // ---------------- API Key / 总开关 ----------------

    /** 兼容旧调用：等于 DeepSeek 厂商的 Key */
    public String getApiKey() {
        return getKey("deepseek");
    }

    /** 兼容旧调用：写入 DeepSeek 厂商的 Key */
    public void setApiKey(String value) {
        setKey("deepseek", value);
    }

    /** 按厂商读取 Key（厂商 id 见 TranslateProvider.keyId） */
    public String getKey(String keyId) {
        if (keyId == null || keyId.isEmpty()) return "";
        String value = sp.getString(PREFIX_KEY + keyId, "");
        return value == null ? "" : value.trim();
    }

    public void setKey(String keyId, String value) {
        if (keyId == null || keyId.isEmpty()) return;
        sp.edit().putString(PREFIX_KEY + keyId, value == null ? "" : value.trim()).apply();
    }

    // ---------------- 服务商选择 ----------------

    public String getAsrProviderId() {
        String value = sp.getString(KEY_ASR_PROVIDER, "");
        return TranslateProvider.findAsr(value).id;
    }

    public void setAsrProviderId(String id) {
        sp.edit().putString(KEY_ASR_PROVIDER, TranslateProvider.findAsr(id).id).apply();
    }

    public String getMtProviderId() {
        String value = sp.getString(KEY_MT_PROVIDER, "");
        return TranslateProvider.findMt(value).id;
    }

    public void setMtProviderId(String id) {
        sp.edit().putString(KEY_MT_PROVIDER, TranslateProvider.findMt(id).id).apply();
    }

    public TranslateProvider getAsrProvider() {
        return TranslateProvider.findAsr(getAsrProviderId());
    }

    public TranslateProvider getMtProvider() {
        return TranslateProvider.findMt(getMtProviderId());
    }

    /** 某服务商的模型覆盖（空 = 用默认模型） */
    public String getModelOverride(String providerId) {
        String value = sp.getString(PREFIX_MODEL + providerId, "");
        return value == null ? "" : value.trim();
    }

    public void setModelOverride(String providerId, String value) {
        if (providerId == null || providerId.isEmpty()) return;
        sp.edit().putString(PREFIX_MODEL + providerId, value == null ? "" : value.trim()).apply();
    }

    /** 上次从服务商 /models 拉取并缓存的模型列表（空 = 没拉过，用内置清单） */
    public List<String> getCachedModels(String providerId) {
        if (providerId == null || providerId.isEmpty()) return new ArrayList<String>();
        return ModelCatalog.decode(sp.getString(PREFIX_MODEL_CACHE + providerId, ""));
    }

    public void setCachedModels(String providerId, List<String> models) {
        if (providerId == null || providerId.isEmpty()) return;
        sp.edit().putString(PREFIX_MODEL_CACHE + providerId,
                ModelCatalog.encode(models)).apply();
    }

    /** 某服务商的 Base URL 覆盖（仅自定义服务商使用） */
    public String getBaseUrlOverride(String providerId) {
        String value = sp.getString(PREFIX_BASE + providerId, "");
        return value == null ? "" : value.trim();
    }

    public void setBaseUrlOverride(String providerId, String value) {
        if (providerId == null || providerId.isEmpty()) return;
        sp.edit().putString(PREFIX_BASE + providerId,
                TranslateProvider.normalizeBaseUrl(value)).apply();
    }

    /** 实际生效的 Base URL（去掉结尾斜杠；自定义服务商为空表示未配置） */
    public String effectiveBaseUrl(TranslateProvider p) {
        if (p == null) return "";
        String override = TranslateProvider.normalizeBaseUrl(getBaseUrlOverride(p.id));
        if (!override.isEmpty()) return override;
        return TranslateProvider.normalizeBaseUrl(p.baseUrl);
    }

    /** 实际生效的模型名（覆盖优先，否则默认模型） */
    public String effectiveModel(TranslateProvider p) {
        if (p == null) return "";
        String override = getModelOverride(p.id);
        return override.isEmpty() ? p.model : override;
    }

    public String getKeyFor(TranslateProvider p) {
        return p == null ? "" : getKey(p.keyId);
    }

    public boolean hasAsrKey() {
        TranslateProvider p = getAsrProvider();
        return p.keyOptional || !getKeyFor(p).isEmpty();
    }

    public boolean hasMtKey() {
        TranslateProvider p = getMtProvider();
        return p.keyOptional || !getKeyFor(p).isEmpty();
    }

    /** ASR 与翻译两个服务商都配置完整才算就绪 */
    public boolean hasApiKey() {
        return hasAsrKey() && hasMtKey();
    }

    /** 某个服务商是否已配置完整（免 Key 服务商不要求 Key；复合 Key 要符合格式；需要模型的要有模型名；Base URL 必须合法） */
    public boolean isProviderConfigured(TranslateProvider p) {
        if (p == null) return false;
        String key = getKeyFor(p);
        if (!p.keyOptional) {
            if (key.isEmpty()) return false;
            if (needsCompositeKey(p.protocol) && !isValidCompositeKey(key)) return false;
        }
        if (p.usesModel && effectiveModel(p).isEmpty()) return false;
        String base = effectiveBaseUrl(p);
        if (base.isEmpty()) return false;
        // Android 9+ 默认禁止明文 HTTP（Manifest 也没有放开 usesCleartextTraffic）。
        // 只接受 HTTPS，避免「配置校验通过、请求却必然报 Cleartext HTTP traffic not permitted」。
        return base.startsWith("https://");
    }

    /** 这些服务商的 Key 需要写成一个字段里的两段：region:key 或 appid:secret */
    public static boolean needsCompositeKey(int protocol) {
        return protocol == TranslateProvider.PROTO_AZURE_TRANSLATOR
                || protocol == TranslateProvider.PROTO_AZURE_SPEECH
                || protocol == TranslateProvider.PROTO_BAIDU;
    }

    private static boolean isValidCompositeKey(String key) {
        int idx = key.indexOf(':');
        return idx > 0 && idx < key.length() - 1
                && !key.substring(0, idx).trim().isEmpty()
                && !key.substring(idx + 1).trim().isEmpty();
    }

    public boolean isAsrConfigured() {
        return isProviderConfigured(getAsrProvider());
    }

    public boolean isMtConfigured() {
        return isProviderConfigured(getMtProvider());
    }

    public boolean isEnabled() {
        return sp.getBoolean(KEY_ENABLED, false);
    }

    public void setEnabled(boolean enabled) {
        sp.edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    // ---------------- 录音与语言 ----------------

    public int getTriggerMode() {
        int value = sp.getInt(KEY_TRIGGER_MODE, TRIGGER_AUTO);
        return value == TRIGGER_HOLD ? TRIGGER_HOLD : TRIGGER_AUTO;
    }

    public void setTriggerMode(int mode) {
        sp.edit().putInt(KEY_TRIGGER_MODE, mode == TRIGGER_HOLD ? TRIGGER_HOLD : TRIGGER_AUTO).apply();
    }

    /** 0 灵敏 / 1 标准 / 2 安静 */
    public int getSensitivity() {
        int value = sp.getInt(KEY_SENSITIVITY, 1);
        if (value < 0) value = 0;
        if (value > 2) value = 2;
        return value;
    }

    public void setSensitivity(int value) {
        if (value < 0) value = 0;
        if (value > 2) value = 2;
        sp.edit().putInt(KEY_SENSITIVITY, value).apply();
    }

    public String getForwardSrc() {
        return normalize(sp.getString(KEY_FORWARD_SRC, "auto"), SRC_CODES, "auto");
    }

    public void setForwardSrc(String code) {
        sp.edit().putString(KEY_FORWARD_SRC, normalize(code, SRC_CODES, "auto")).apply();
    }

    public String getForwardDst() {
        return normalize(sp.getString(KEY_FORWARD_DST, "en"), DST_CODES, "en");
    }

    public void setForwardDst(String code) {
        sp.edit().putString(KEY_FORWARD_DST, normalize(code, DST_CODES, "en")).apply();
    }

    public String getReverseDst() {
        return normalize(sp.getString(KEY_REVERSE_DST, "zh"), DST_CODES, "zh");
    }

    public void setReverseDst(String code) {
        sp.edit().putString(KEY_REVERSE_DST, normalize(code, DST_CODES, "zh")).apply();
    }

    // ---------------- 输出与上报 ----------------

    /**
     * 输出模式：仅译文 / 原文+译文 / 原文+多语言。默认原文+译文（中英双语）。
     * 旧版本只有 translate_chatbox_format 一个键，未设置新键时按旧键迁移读取。
     */
    public int getOutputMode() {
        int value;
        if (sp.contains(KEY_OUTPUT_MODE)) {
            value = sp.getInt(KEY_OUTPUT_MODE, MODE_BILINGUAL);
        } else {
            int legacy = sp.getInt(KEY_CHATBOX_FORMAT, FORMAT_BILINGUAL);
            value = legacy == FORMAT_TRANSLATION_ONLY ? MODE_TRANSLATION_ONLY : MODE_BILINGUAL;
        }
        if (value < MODE_TRANSLATION_ONLY || value > MODE_MULTILINGUAL) value = MODE_BILINGUAL;
        return value;
    }

    public void setOutputMode(int mode) {
        if (mode < MODE_TRANSLATION_ONLY || mode > MODE_MULTILINGUAL) mode = MODE_BILINGUAL;
        sp.edit().putInt(KEY_OUTPUT_MODE, mode).apply();
    }

    /** 兼容旧调用：多语言模式按“原文+译文”对待 */
    public int getChatboxFormat() {
        return getOutputMode() == MODE_TRANSLATION_ONLY ? FORMAT_TRANSLATION_ONLY : FORMAT_BILINGUAL;
    }

    public void setChatboxFormat(int format) {
        setOutputMode(format == FORMAT_TRANSLATION_ONLY ? MODE_TRANSLATION_ONLY : MODE_BILINGUAL);
    }

    /** 多语言模式选中的语言（按 en, ja, ko, ru 固定顺序返回；没选过默认全选） */
    public List<String> getMultiLangs() {
        String raw = sp.getString(KEY_MULTI_LANGS, "en,ja,ko,ru");
        List<String> selected = new ArrayList<String>();
        if (raw != null) {
            for (String token : raw.split(",")) {
                String t = token.trim();
                if (!t.isEmpty() && !selected.contains(t)) selected.add(t);
            }
        }
        List<String> ordered = new ArrayList<String>();
        for (String code : MULTI_LANG_CODES) {
            if (selected.contains(code)) ordered.add(code);
        }
        if (ordered.isEmpty()) {
            for (String code : MULTI_LANG_CODES) ordered.add(code);
        }
        return ordered;
    }

    public void setMultiLangs(Collection<String> selected) {
        StringBuilder sb = new StringBuilder();
        for (String code : MULTI_LANG_CODES) {
            if (selected != null && selected.contains(code)) {
                if (sb.length() > 0) sb.append(',');
                sb.append(code);
            }
        }
        if (sb.length() == 0) sb.append("en");
        sp.edit().putString(KEY_MULTI_LANGS, sb.toString()).apply();
    }

    /** 翻译失败时是否启用 DeepSeek 备用（默认关） */
    public boolean isMtFallbackEnabled() {
        return sp.getBoolean(KEY_MT_FALLBACK, false);
    }

    public void setMtFallbackEnabled(boolean value) {
        sp.edit().putBoolean(KEY_MT_FALLBACK, value).apply();
    }

    /** 语音识别失败时是否启用 DeepSeek 备用（默认关） */
    public boolean isAsrFallbackEnabled() {
        return sp.getBoolean(KEY_ASR_FALLBACK, false);
    }

    public void setAsrFallbackEnabled(boolean value) {
        sp.edit().putBoolean(KEY_ASR_FALLBACK, value).apply();
    }

    /** 翻译进行时暂停「设备状态 / 歌词」上屏；默认开 */
    public boolean isPauseReportDuringTranslate() {
        return sp.getBoolean(KEY_PAUSE_REPORT, true);
    }

    public void setPauseReportDuringTranslate(boolean value) {
        sp.edit().putBoolean(KEY_PAUSE_REPORT, value).apply();
    }

    // ---------------- 思考模式与自定义提示词 ----------------

    /** AI 翻译是否开启思考模式；默认关（更快、更省） */
    public boolean isThinkingEnabled() {
        return sp.getBoolean(KEY_THINKING_ON, false);
    }

    public void setThinkingEnabled(boolean value) {
        sp.edit().putBoolean(KEY_THINKING_ON, value).apply();
    }

    /** 思考强度：low / high / max，默认 high；非法值回落到 high */
    public String getThinkingEffort() {
        String value = sp.getString(KEY_THINKING_EFFORT, DEFAULT_THINKING_EFFORT);
        return DeepSeekClient.normalizeThinkingEffort(value);
    }

    public void setThinkingEffort(String effort) {
        sp.edit().putString(KEY_THINKING_EFFORT, DeepSeekClient.normalizeThinkingEffort(effort)).apply();
    }

    /** 自定义正向提示词；空字符串表示用内置默认提示词 */
    public String getForwardPrompt() {
        String value = sp.getString(KEY_PROMPT_FORWARD, "");
        return value == null ? "" : value.trim();
    }

    public void setForwardPrompt(String value) {
        sp.edit().putString(KEY_PROMPT_FORWARD, value == null ? "" : value.trim()).apply();
    }

    /** 自定义反向提示词；空字符串表示用内置默认提示词 */
    public String getReversePrompt() {
        String value = sp.getString(KEY_PROMPT_REVERSE, "");
        return value == null ? "" : value.trim();
    }

    public void setReversePrompt(String value) {
        sp.edit().putString(KEY_PROMPT_REVERSE, value == null ? "" : value.trim()).apply();
    }

    /** 反向监听（外放拾音）开关；默认关，重启后保持上次选择 */
    public boolean isReverseOn() {
        return sp.getBoolean(KEY_REVERSE_ON, false);
    }

    public void setReverseOn(boolean value) {
        sp.edit().putBoolean(KEY_REVERSE_ON, value).apply();
    }

    /** 反向译文是否同步发到 Chatbox；默认关（只在手机悬浮窗看） */
    public boolean isReverseToChatbox() {
        return sp.getBoolean(KEY_REVERSE_CHATBOX, false);
    }

    public void setReverseToChatbox(boolean value) {
        sp.edit().putBoolean(KEY_REVERSE_CHATBOX, value).apply();
    }

    // ---------------- 每日上限 ----------------

    public int getDailyLimit() {
        int value = sp.getInt(KEY_DAILY_LIMIT, DEFAULT_DAILY_LIMIT);
        if (value < 0) value = 0;
        return value;
    }

    /** 传 0 表示不限制 */
    public void setDailyLimit(int value) {
        if (value < 0) value = 0;
        sp.edit().putInt(KEY_DAILY_LIMIT, value).apply();
    }

    private static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    /** 今日已用次数（跨天自动归零，不改动存储；真正写入在 consume 时） */
    public int getUsedToday() {
        if (!today().equals(sp.getString(KEY_USED_DATE, ""))) return 0;
        return sp.getInt(KEY_USED_COUNT, 0);
    }

    public boolean hasQuota() {
        int limit = getDailyLimit();
        return limit <= 0 || getUsedToday() < limit;
    }

    /** 消耗一次额度；超过当日上限返回 false（不计入） */
    public synchronized boolean tryConsumeQuota() {
        String today = today();
        int used = today.equals(sp.getString(KEY_USED_DATE, "")) ? sp.getInt(KEY_USED_COUNT, 0) : 0;
        int limit = getDailyLimit();
        if (limit > 0 && used >= limit) {
            // 跨天时把计数写回去
            if (used == 0) {
                sp.edit().putString(KEY_USED_DATE, today).putInt(KEY_USED_COUNT, 0).apply();
            }
            return false;
        }
        sp.edit().putString(KEY_USED_DATE, today).putInt(KEY_USED_COUNT, used + 1).apply();
        return true;
    }

    // ---------------- 悬浮球位置 ----------------

    public int getOverlayX() {
        return sp.getInt(KEY_OVERLAY_X, -1);
    }

    public int getOverlayY() {
        return sp.getInt(KEY_OVERLAY_Y, -1);
    }

    public void saveOverlayPosition(int x, int y) {
        sp.edit().putInt(KEY_OVERLAY_X, x).putInt(KEY_OVERLAY_Y, y).apply();
    }

    // ---------------- 语言代码 ----------------

    private static String normalize(String code, String[] allowed, String fallback) {
        if (code != null) {
            for (String item : allowed) {
                if (item.equals(code)) return code;
            }
        }
        return fallback;
    }

    public static String languageLabel(Context context, String code) {
        if ("auto".equals(code)) return context.getString(R.string.translate_lang_auto);
        if ("zh".equals(code)) return context.getString(R.string.translate_lang_zh);
        if ("en".equals(code)) return context.getString(R.string.translate_lang_en);
        if ("ja".equals(code)) return context.getString(R.string.translate_lang_ja);
        if ("ko".equals(code)) return context.getString(R.string.translate_lang_ko);
        if ("ru".equals(code)) return context.getString(R.string.translate_lang_ru);
        return code;
    }

    /** 给翻译提示词用的英文语言名 */
    public static String promptLanguageName(String code) {
        if ("zh".equals(code)) return "Simplified Chinese";
        if ("en".equals(code)) return "English";
        if ("ja".equals(code)) return "Japanese";
        if ("ko".equals(code)) return "Korean";
        if ("ru".equals(code)) return "Russian";
        return "English";
    }
}
