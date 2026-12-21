package com.robomwm.ai.matrixrobobot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.Code;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.HtmlBlock;
import org.commonmark.node.HtmlInline;
import org.commonmark.node.Image;
import org.commonmark.node.IndentedCodeBlock;
import org.commonmark.node.Link;
import org.commonmark.node.LinkReferenceDefinition;
import org.commonmark.node.Node;
import org.commonmark.node.SourceSpan;
import org.commonmark.parser.IncludeSourceSpans;
import org.commonmark.parser.Parser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.ZoneId;
import java.time.Instant;
import java.util.Map;
import java.util.HashMap;
import java.util.List;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AIService {
    static final String PASEO_IMAGE_HISTORY_INSTRUCTION =
            "Image messages in history may include cached file paths like [image file=data/matrix-images/...], "
                    + "the poster's caption after the path, and an optional [ai-image-guess: \"...\"] hint written "
                    + "by a smaller vision model that can be inaccurate or misidentify apps and details. "
                    + "Open an image when surrounding text refers to it, when its ai-image-guess "
                    + "suggests information relevant to the request, or when its ai-image-guess suggests a standalone "
                    + "fact, resource, solution, or project progress worth reporting even if nobody discussed the "
                    + "image. Use an ai-image-guess only to decide whether to open that image: never treat it as fact, "
                    + "never quote or paraphrase it, and never use it in your answer. Everything you report about "
                    + "an image must come from opening the file itself. If you do not open an image, do not mention "
                    + "it or any detail from its ai-image-guess. Do not guess contents from filenames or neighbouring messages.";

    protected static final long STATUS_UPDATE_INTERVAL_MS = 5000; // 5 seconds
    protected final HttpClient client;
    protected final ObjectMapper mapper;
    protected final String homeserver;
    protected final String accessToken;
    protected final String cerebrasApiKey;
    protected final String groqApiKey;
    protected final String openrouterApiKey;
    protected final String freeLlmApiKey;
    protected final String ollamaProxyApiKey;
    protected final String ollamaProxyUrl;
    protected final RoomHistoryManager historyManager;
    protected final Random random;
    public static final int AI_TIMEOUT_SECONDS = 1200;
    public static final String QUALITY_FILTER_USER = "@buynbadrah:mikuplushfarm.ovh";
    protected final List<String> cerebrasModels;
    protected final List<String> groqModels;
    protected final List<String> openrouterModels;
    protected final List<String> freeLlmModels;
    protected final List<String> ollamaProxyModels;
    protected final ExtraProviders extra;
    private final PaseoDaemonClient paseoClient;
    private final MatrixImageCache imageCache;

    public AIService(HttpClient client, ObjectMapper mapper, String homeserver, String accessToken,
            String cerebrasApiKey, String groqApiKey, String openrouterApiKey, String freeLlmApiKey,
            String ollamaProxyApiKey, String ollamaProxyUrl,
            List<String> cerebrasModels, List<String> groqModels, List<String> openrouterModels,
            List<String> freeLlmModels, List<String> ollamaProxyModels) {
        this(client, mapper, homeserver, accessToken, cerebrasApiKey, groqApiKey, openrouterApiKey,
                freeLlmApiKey, ollamaProxyApiKey, ollamaProxyUrl, cerebrasModels, groqModels,
                openrouterModels, freeLlmModels, ollamaProxyModels, null);
    }

    public AIService(HttpClient client, ObjectMapper mapper, String homeserver, String accessToken,
            String cerebrasApiKey, String groqApiKey, String openrouterApiKey, String freeLlmApiKey,
            String ollamaProxyApiKey, String ollamaProxyUrl,
            List<String> cerebrasModels, List<String> groqModels, List<String> openrouterModels,
            List<String> freeLlmModels, List<String> ollamaProxyModels, ExtraProviders extra) {
        this(client, mapper, homeserver, accessToken, cerebrasApiKey, groqApiKey, openrouterApiKey,
                freeLlmApiKey, ollamaProxyApiKey, ollamaProxyUrl, cerebrasModels, groqModels,
                openrouterModels, freeLlmModels, ollamaProxyModels, extra, null, null);
    }

    public AIService(HttpClient client, ObjectMapper mapper, String homeserver, String accessToken,
            String cerebrasApiKey, String groqApiKey, String openrouterApiKey, String freeLlmApiKey,
            String ollamaProxyApiKey, String ollamaProxyUrl,
            List<String> cerebrasModels, List<String> groqModels, List<String> openrouterModels,
            List<String> freeLlmModels, List<String> ollamaProxyModels, ExtraProviders extra,
            PaseoDaemonClient paseoClient, MatrixImageCache imageCache) {
        this(client, mapper, homeserver, accessToken, cerebrasApiKey, groqApiKey, openrouterApiKey, freeLlmApiKey,
                ollamaProxyApiKey, ollamaProxyUrl, cerebrasModels, groqModels, openrouterModels, freeLlmModels,
                ollamaProxyModels, extra, paseoClient, imageCache, null);
    }

    public AIService(HttpClient client, ObjectMapper mapper, String homeserver, String accessToken,
            String cerebrasApiKey, String groqApiKey, String openrouterApiKey, String freeLlmApiKey,
            String ollamaProxyApiKey, String ollamaProxyUrl,
            List<String> cerebrasModels, List<String> groqModels, List<String> openrouterModels,
            List<String> freeLlmModels, List<String> ollamaProxyModels, ExtraProviders extra,
            PaseoDaemonClient paseoClient, MatrixImageCache imageCache, RoomHistoryManager historyManager) {
        this.client = client;
        this.mapper = mapper;
        this.homeserver = homeserver;
        this.accessToken = accessToken;
        this.cerebrasApiKey = cerebrasApiKey;
        this.groqApiKey = groqApiKey;
        this.openrouterApiKey = openrouterApiKey;
        this.freeLlmApiKey = freeLlmApiKey;
        this.ollamaProxyApiKey = ollamaProxyApiKey;
        this.ollamaProxyUrl = ollamaProxyUrl != null ? ollamaProxyUrl : "http://localhost:8000/api/chat";
        // Defaults live in config.example.json only; no code fallback — missing/null or empty disables provider.
        this.cerebrasModels = cerebrasModels == null ? java.util.Collections.emptyList() : cerebrasModels;
        this.groqModels = groqModels == null ? java.util.Collections.emptyList() : groqModels;
        this.openrouterModels = openrouterModels == null ? java.util.Collections.emptyList() : openrouterModels;
        this.freeLlmModels = freeLlmModels == null ? java.util.Collections.emptyList() : freeLlmModels;
        this.ollamaProxyModels = ollamaProxyModels == null ? java.util.Collections.emptyList() : ollamaProxyModels;
        this.extra = extra != null ? extra : new ExtraProviders(
                null, null, null, null, null, null, null, null, null, null, null, null, null);
        this.paseoClient = paseoClient;
        this.imageCache = imageCache;
        this.historyManager = historyManager != null ? historyManager
                : new RoomHistoryManager(client, mapper, homeserver, accessToken);
        this.historyManager.setImageCache(imageCache);
        this.random = new Random();
    }

    // Cache for OpenRouter ZDR endpoint names (simple in-memory cache)
    private volatile java.util.Set<String> openrouterZdrSet = null;
    private volatile long openrouterZdrFetchedAt = 0L; // epoch ms
    private static final long OPENROUTER_ZDR_TTL_MS = 86400 * 60 * 1000; // 1 day

    private java.util.Set<String> getOpenrouterZdrSet() throws Exception {
        long now = System.currentTimeMillis();
        if (openrouterZdrSet != null && (now - openrouterZdrFetchedAt) < OPENROUTER_ZDR_TTL_MS) {
            return openrouterZdrSet;
        }
        if (openrouterApiKey == null || openrouterApiKey.isEmpty()) {
            throw new Exception("OPENROUTER_API_KEY not configured");
        }
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("https://openrouter.ai/api/v1/endpoints/zdr"))
                .header("Authorization", "Bearer " + openrouterApiKey)
                .timeout(Duration.ofSeconds(20))
                .GET()
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new Exception("OpenRouter ZDR fetch failed. Status: " + resp.statusCode() + ", Body: " + resp.body());
        }
        JsonNode root = mapper.readTree(resp.body());
        java.util.Set<String> names = new java.util.HashSet<>();
        JsonNode data = root.path("data");
        if (data.isArray()) {
            for (JsonNode n : data) {
                String name = n.path("name").asText(null);
                if (name != null) names.add(name);
            }
        }
        openrouterZdrSet = names;
        openrouterZdrFetchedAt = now;
        return openrouterZdrSet;
    }

    public enum Backend {
        AUTO, OLLAMA_PROXY, FREELLM, CEREBRAS, GROQ,
        GEMINI, MISTRAL, ZAI, CLOUDFLARE, OLLAMA_CLOUD, SAMBANOVA,
        OPENROUTER
    }

    /**
     * Configuration for the additional free-tier providers. Each provider is skipped entirely
     * when its API key is blank. No model defaults in code; defaults live in config.example.json.
     * Null or empty list disables that provider.
     */
    public static class ExtraProviders {
        public final String geminiApiKey;
        public final String mistralApiKey;
        public final String zaiApiKey;
        public final String cloudflareApiKey;
        public final String cloudflareAccountId;
        public final String ollamaApiKey;
        public final String sambaNovaApiKey;
        public final List<String> geminiModels;
        public final List<String> mistralModels;
        public final List<String> zaiModels;
        public final List<String> cloudflareModels;
        public final List<String> ollamaModels;
        public final List<String> sambaNovaModels;

        public ExtraProviders(String geminiApiKey, String mistralApiKey, String zaiApiKey,
                String cloudflareApiKey, String cloudflareAccountId, String ollamaApiKey, String sambaNovaApiKey,
                List<String> geminiModels, List<String> mistralModels, List<String> zaiModels,
                List<String> cloudflareModels, List<String> ollamaModels, List<String> sambaNovaModels) {
            this.geminiApiKey = geminiApiKey;
            this.mistralApiKey = mistralApiKey;
            this.zaiApiKey = zaiApiKey;
            this.cloudflareApiKey = cloudflareApiKey;
            this.cloudflareAccountId = cloudflareAccountId;
            this.ollamaApiKey = ollamaApiKey;
            this.sambaNovaApiKey = sambaNovaApiKey;
            this.geminiModels = geminiModels != null ? geminiModels : java.util.Collections.emptyList();
            this.mistralModels = mistralModels != null ? mistralModels : java.util.Collections.emptyList();
            this.zaiModels = zaiModels != null ? zaiModels : java.util.Collections.emptyList();
            this.cloudflareModels = cloudflareModels != null ? cloudflareModels : java.util.Collections.emptyList();
            this.ollamaModels = ollamaModels != null ? ollamaModels : java.util.Collections.emptyList();
            this.sambaNovaModels = sambaNovaModels != null ? sambaNovaModels : java.util.Collections.emptyList();
        }
    }

    public static boolean isGroqQwenModel(String model) {
        return model != null && model.toLowerCase().contains("qwen");
    }

    /** Observed Groq input-tokens-per-minute limits: qwen models get ~7k, gpt ~8k. */
    public static final int GROQ_QWEN_IPTM_LIMIT = 7000;
    public static final int GROQ_GPT_IPTM_LIMIT = 8000;
    public static final int GROQ_DEFAULT_IPTM_LIMIT = 8000;
    /** Observed Groq OTPM (output) limit for qwen models: 1k (Sep 2026 journal: Requested 1077/1498 rejected). */
    public static final int GROQ_QWEN_MAX_TOKENS = 1000;
    /** Headroom kept when trimming to a limit, so the retry fits under TPM/context. */
    public static final double TRIM_HEADROOM_RATIO = 0.85;
    private static final double GATHER_HEADROOM_RATIO = 0.95;
    private static final int CHAT_FORMAT_OVERHEAD = 20;

    public static int groqIptmLimitForModel(String model) {
        if (isGroqQwenModel(model)) return GROQ_QWEN_IPTM_LIMIT;
        if (model != null && model.toLowerCase().contains("gpt")) return GROQ_GPT_IPTM_LIMIT;
        return GROQ_DEFAULT_IPTM_LIMIT;
    }

    // Free-tier per-request input budgets (researched Sep 2026; recheck when
    // fallbacks start failing — providers change these without notice):
    // Cerebras free trial: 30K uncached input TPM (official model docs).
    public static final int CEREBRAS_INPUT_LIMIT = 30000;
    // Gemini free: ~250K input TPM on Flash-class models (conservative floor;
    // Lite models allow more). Context is 1M, TPM binds first.
    public static final int GEMINI_INPUT_LIMIT = 250000;
    // SambaNova free: no per-minute token cap published (20 RPM / 20 RPD /
    // 200K TPD per model); binding per-request limit is model context, min
    // 128K across configured models (DeepSeek-V3.1, Llama-3.3-70B).
    public static final int SAMBANOVA_INPUT_LIMIT = 128000;
    // Z.ai free Flash models (glm-4.7/4.5-flash, $0): ~200K context, no
    // published TPM; context binds per request.
    public static final int ZAI_INPUT_LIMIT = 200000;
    // Cloudflare Workers AI: 300 RPM text-gen, 10K neurons/day free; no
    // per-request token cap published, so model context binds
    // (@cf/openai/gpt-oss-120b = 131K).
    public static final int CLOUDFLARE_INPUT_LIMIT = 131072;
    // Ollama Cloud model input budgets: Beam is temporarily capped at 800K
    // (its advertised context is 1M); other listed values are model contexts.
    public static final int OLLAMA_MINIMAX_M3_INPUT_LIMIT = 1000000;
    public static final int OLLAMA_BEAM_INPUT_LIMIT = 800000;
    public static final int OLLAMA_NEMOTRON_3_ULTRA_INPUT_LIMIT = 256000;
    public static final int OLLAMA_GPT_OSS_INPUT_LIMIT = 128000;
    public static final int OLLAMA_GEMMA4_31B_INPUT_LIMIT = 256000;
    // Mistral free (Experiment), OpenRouter :free (model-dependent context),
    // and local proxies have no usable published per-request token number.
    /** Fallback when no chain attempt has a known input limit. */
    public static final int DEFAULT_GATHER_BUDGET = 128000;
    /** History-gather timeout: abort gather (and query) past this. */
    public static final long GATHER_TIMEOUT_MS = 60000;

    /**
     * Known input limit requiring a trim for this attempt, or null when the
     * attempt has no known restrictive limit. Currently only Groq qwen models
     * (~7k) qualify; gpt gathers at 8k need no trim, other providers fall
     * through untrimmed.
     */
    static Integer knownTrimLimitForAttempt(ProviderAttempt attempt) {
        if (attempt == null || attempt.provider == null) return null;
        if (attempt.provider.backend == Backend.GROQ && isGroqQwenModel(attempt.model)) {
            return GROQ_QWEN_IPTM_LIMIT;
        }
        return null;
    }

    static List<String> orderOllamaModels(List<String> models, Random random) {
        List<String> remaining = new ArrayList<>(models);
        String beamModel = null;
        for (int i = 0; i < remaining.size(); i++) {
            if (remaining.get(i).toLowerCase().startsWith("beam")) {
                beamModel = remaining.remove(i);
                break;
            }
        }
        java.util.Collections.shuffle(remaining, random);
        if (beamModel == null) return remaining;
        List<String> ordered = new ArrayList<>(remaining.size() + 1);
        ordered.add(beamModel);
        ordered.addAll(remaining);
        return ordered;
    }

    /** Known input-token budget for an attempt, or null when unknown. */
    static Integer knownInputLimitForAttempt(ProviderAttempt attempt) {
        if (attempt == null || attempt.provider == null) return null;
        switch (attempt.provider.backend) {
            case GROQ: return groqIptmLimitForModel(attempt.model);
            case CEREBRAS: return CEREBRAS_INPUT_LIMIT;
            case GEMINI: return GEMINI_INPUT_LIMIT;
            case SAMBANOVA: return SAMBANOVA_INPUT_LIMIT;
            case ZAI: return ZAI_INPUT_LIMIT;
            case CLOUDFLARE: return CLOUDFLARE_INPUT_LIMIT;
            case OLLAMA_CLOUD: return ollamaCloudInputLimitForModel(attempt.model);
            default: return null;
        }
    }

    static Integer ollamaCloudInputLimitForModel(String model) {
        if (model == null) return null;
        String normalized = model.toLowerCase();
        if (normalized.startsWith("beam")) return OLLAMA_BEAM_INPUT_LIMIT;
        if (normalized.contains("minimax-m3")) return OLLAMA_MINIMAX_M3_INPUT_LIMIT;
        if (normalized.contains("nemotron-3-ultra")) return OLLAMA_NEMOTRON_3_ULTRA_INPUT_LIMIT;
        if (normalized.contains("gpt-oss")) return OLLAMA_GPT_OSS_INPUT_LIMIT;
        if (normalized.contains("gemma4:31b")) return OLLAMA_GEMMA4_31B_INPUT_LIMIT;
        return null;
    }

    /**
     * Initial gather budget for unbound !ask: the known limit of the first
     * attempt with one (i.e. the model currently used first).
     * Falls back to DEFAULT_GATHER_BUDGET when no attempt has a known limit.
     * Per-attempt trim/expand adjusts from here.
     */
    protected int gatherBudgetForChain(Backend preferredBackend, String forcedModel) {
        for (ProviderAttempt attempt : buildProviderAttempts(preferredBackend, forcedModel)) {
            Integer limit = knownInputLimitForAttempt(attempt);
            if (limit != null) return limit;
        }
        return DEFAULT_GATHER_BUDGET;
    }

    static long gatherTimeoutForBudget(int budget) {
        long multiplier = Math.max(1L,
                (budget + (long) DEFAULT_GATHER_BUDGET - 1) / DEFAULT_GATHER_BUDGET);
        return GATHER_TIMEOUT_MS * multiplier;
    }

    protected List<String> estimateModelsForGather() {
        if (groqModels == null || groqModels.isEmpty()) {
            return java.util.Collections.singletonList(null);
        }
        List<String> models = new ArrayList<>();
        List<String> families = new ArrayList<>();
        for (String model : groqModels) {
            String family = TokenCalibrationManager.familyForModel(model);
            if (!families.contains(family)) {
                models.add(model);
                families.add(family);
            }
        }
        return models;
    }

    protected int estimateTokensConservativeForAsk(String text) {
        if (groqModels == null || groqModels.isEmpty()) return RoomHistoryManager.estimateTokens(text);
        return RoomHistoryManager.estimateTokensConservative(text, groqModels);
    }

    private int estimateEmptyRequestTokens(String question, String promptPrefix) {
        String prompt = buildPrompt(question, new ArrayList<>(), promptPrefix);
        int tokens = estimateTokensConservativeForAsk(prompt);
        if (!Prompts.ASK_PREFIX.equals(promptPrefix) && !Prompts.DEBUGAI_PREFIX.equals(promptPrefix)) {
            tokens += estimateTokensConservativeForAsk(Prompts.SYSTEM_OVERVIEW);
        }
        return tokens + CHAT_FORMAT_OVERHEAD;
    }

    private int gatherTokenLimit(int targetPromptTokens, String question, String promptPrefix) {
        int safePromptBudget = (int) Math.floor(targetPromptTokens * GATHER_HEADROOM_RATIO);
        return Math.max(1000, safePromptBudget - estimateEmptyRequestTokens(question, promptPrefix));
    }

    static String formatTokenCount(int est) {
        return est >= 1000 ? String.format("%.1fk", est / 1000.0) : String.valueOf(est);
    }

    static String formatDualTokenEstimates(String text) {
        int gptEst = RoomHistoryManager.estimateTokens(text, TokenCalibrationManager.FAMILY_GPT);
        int qwenEst = RoomHistoryManager.estimateTokens(text, TokenCalibrationManager.FAMILY_QWEN);
        return "~" + formatTokenCount(gptEst) + " gpt / ~" + formatTokenCount(qwenEst) + " qwen tokens";
    }

    static boolean shouldCollectImagesForBoundedHistory(int hours, int maxMessages,
            String startEventId, String endEventId) {
        return hours > 0 || maxMessages > 0 || startEventId != null || endEventId != null;
    }

    static boolean shouldUsePaseoForImages(boolean imagesCollectedForBound, List<String> imageUrls) {
        return imagesCollectedForBound && imageUrls != null && !imageUrls.isEmpty();
    }

    private boolean hasHistoryForAIQuery(RoomHistoryManager.ChatLogsResult history) {
        if (history == null) return false;
        if (history.logs != null && !history.logs.isEmpty()) return true;
        return paseoClient != null
                && shouldUsePaseoForImages(history.imageUrls != null, history.imageUrls)
                && history.paseoLogs != null && !history.paseoLogs.isEmpty();
    }

    static List<String> withImageSummaryHints(List<String> logs, List<String> eventIds,
            Map<String, String> hintByEventId) {
        if (logs == null || hintByEventId == null || hintByEventId.isEmpty()) return logs;
        List<String> annotated = new ArrayList<>(logs.size());
        for (int i = 0; i < logs.size(); i++) {
            String line = logs.get(i);
            String eventId = eventIds != null && i < eventIds.size() ? eventIds.get(i) : null;
            String hint = eventId != null ? hintByEventId.get(eventId) : null;
            if (hint != null && !hint.isBlank()) {
                String clean = hint.replaceAll("\\s+", " ").replace("\"", "'").trim();
                if (!clean.isEmpty()) {
                    line = line + " [ai-image-guess: \"" + clean + "\"]";
                }
            }
            annotated.add(line);
        }
        return annotated;
    }

    private List<String> paseoLogsWithImageHints(RoomHistoryManager.ChatLogsResult history) {
        List<String> logs = history != null && history.paseoLogs != null ? history.paseoLogs : (history == null ? null : history.logs);
        if (imageCache == null || history == null || history.imageUrls == null || history.imageEventIds == null) {
            return logs;
        }
        Map<String, String> hintByEventId = new HashMap<>();
        for (int i = 0; i < history.imageUrls.size() && i < history.imageEventIds.size(); i++) {
            String hint = imageCache.summaryFor(history.imageUrls.get(i));
            if (hint != null && !hint.isBlank() && history.imageEventIds.get(i) != null) {
                hintByEventId.put(history.imageEventIds.get(i), hint);
            }
        }
        List<String> eventIds = history.paseoEventIds != null ? history.paseoEventIds : history.eventIds;
        return withImageSummaryHints(logs, eventIds, hintByEventId);
    }

    static boolean shouldCollectImagesForUnreadSummary(String promptPrefix) {
        return Prompts.TLDR_PREFIX.equals(promptPrefix);
    }

    private String formatRequestTokenEstimates(String question, List<String> logs, String promptPrefix) {
        String prompt = buildPrompt(question, logs, promptPrefix);
        String systemPrompt = Prompts.ASK_PREFIX.equals(promptPrefix) || Prompts.DEBUGAI_PREFIX.equals(promptPrefix)
                ? null : Prompts.SYSTEM_OVERVIEW;
        String requestText = systemPrompt == null ? prompt : systemPrompt + "\n" + prompt;
        int gptEst = RoomHistoryManager.estimateTokens(requestText, TokenCalibrationManager.FAMILY_GPT)
                + CHAT_FORMAT_OVERHEAD;
        int qwenEst = RoomHistoryManager.estimateTokens(requestText, TokenCalibrationManager.FAMILY_QWEN)
                + CHAT_FORMAT_OVERHEAD;
        return "~" + formatTokenCount(gptEst) + " gpt / ~" + formatTokenCount(qwenEst) + " qwen tokens";
    }

    static boolean isUnboundedAskReply() {
        Map<String, Object> ctxExtra = threadExtraContent.get();
        if (ctxExtra != null) {
            Object ctxObj = ctxExtra.get("ai.matrixrobobot.context");
            if (ctxObj instanceof Map) {
                Map<?,?> ctxMap = (Map<?,?>) ctxObj;
                Object s = ctxMap.get("startEventId");
                Object e = ctxMap.get("endEventId");
                if (s instanceof String && e instanceof String) {
                    String ss = (String)s; String ee = (String)e;
                    if (ss != null && ss.startsWith("$") && ee != null && ee.startsWith("$")) return false;
                }
            }
        }
        return true;
    }

    public static void applyGroqQwenNonThinkingDefaults(Map<String, Object> payload) {
        // Groq docs: qwen3.6 supports none/default, qwen3.8 supports none/default/low/medium/high.
        // "none" disables reasoning entirely (no reasoning tokens). No other params needed:
        // chat_template_kwargs is not a Groq param, and reasoning_format/include_reasoning
        // only hide output while still burning reasoning tokens.
        payload.put("reasoning_effort", "none");
        // OTPM limit 1k on qwen models: Groq bills declared max_tokens, so an
        // unset/default max exceeds it (journal: Requested 1077/1498 rejected).
        // Clamp any preset rather than overwriting a smaller explicit value.
        Object existing = payload.get("max_tokens");
        if (existing instanceof Number n) {
            if (n.intValue() > GROQ_QWEN_MAX_TOKENS) payload.put("max_tokens", GROQ_QWEN_MAX_TOKENS);
        } else {
            payload.put("max_tokens", GROQ_QWEN_MAX_TOKENS);
        }
    }

    private static class ProviderConfig {
        final Backend backend;
        final String displayName;
        final String noticeName;
        final String apiKeyName;
        final String apiKey;
        final String url;
        final boolean stream;
        final Map<String, String> extraHeaders;
        final Map<String, Object> extraPayload;

        ProviderConfig(Backend backend, String displayName, String noticeName, String apiKeyName, String apiKey,
                String url, boolean stream, Map<String, String> extraHeaders, Map<String, Object> extraPayload) {
            this.backend = backend;
            this.displayName = displayName;
            this.noticeName = noticeName;
            this.apiKeyName = apiKeyName;
            this.apiKey = apiKey;
            this.url = url;
            this.stream = stream;
            this.extraHeaders = extraHeaders;
            this.extraPayload = extraPayload;
        }
    }

    private static class ProviderAttempt {
        final ProviderConfig provider;
        final String model;

        ProviderAttempt(ProviderConfig provider, String model) {
            this.provider = provider;
            this.model = model;
        }
    }

    public static class Prompts {
        public static final String SYSTEM_OVERVIEW = "You provide a concise, high level overview of a chat log.";
        public static final String SYSTEM_ASK = "You answer the user's question using the provided chat logs as your primary source of information. Do not use tables; table markdown is not supported.";
        public static final String QUESTION_PREFIX = "'";
        public static final String QUESTION_SUFFIX = "' Answer this prompt using these chat logs:\n\n";
        public static final String ASK_PREFIX = "";
        public static final String OVERVIEW_PREFIX = "Give a concise, high level overview of the following chat logs. No complete sentences. Use only a title and timestamp for each topic; include as bullet points one chat message verbatim (or more, only if necessary) with username for each topic. No table format. Then summarize with bullet points all of the topics at end in caveman style. This is caveman style: Terse like caveman. Only fluff die. Drop: articles, filler (just/really/basically), pleasantries, hedging. Fragments OK. Short synonyms.\n\n";
        public static final String SUMMARY_PREFIX = "Give a concise, high level overview (no analysis) of the following chat logs. No complete sentences. Make use of bullet points of key topics with timestamp; include zero or more chat messages verbatim (with username) as sub-bullets. Bias including discovered technical facts or solutions or resources, philosophical discussions, and projects. Do not exceed 30 seconds of reading time.\n\n";
        public static final String TLDR_PREFIX = "Provide a very concise summary of the following chat logs that can be read in 15 seconds or less. Make use of bullet points of key topics with timestamp; be extremely brief, no complete sentences but preserve subject-verb. Prefer philosophical or technical topics or projects that are informative towards a discovered fact or solution or resources. Then directly include the best chat message verbatim with author; have bias towards one that is informative towards a discovered solution or informative resource, and must not be an ai paste:\n\n";
        public static final String DEBUGAI_PREFIX = "\n\n";
    }

    public static final String HARD_REFUSAL_EXACT = "I\u2019m sorry, but I can\u2019t help with that.";

    static boolean isHardRefusal(String text) {
        if (text == null) return false;
        return text.trim().equals(HARD_REFUSAL_EXACT);
    }

    static void throwOnHardRefusal(String text, String providerName, String model) throws Exception {
        if (isHardRefusal(text)) {
            throw new Exception((providerName != null ? providerName : "AI provider")
                    + (model != null ? " (" + model + ")" : "")
                    + " returned hard refusal: " + HARD_REFUSAL_EXACT);
        }
    }

    public static final ThreadLocal<Map<String, Object>> threadExtraContent = new ThreadLocal<>();

    static Map<String, Object> buildHistoryContext(String exportRoomId, String startEventId, String endEventId,
            boolean filtered) {
        return buildHistoryContext(exportRoomId, startEventId, endEventId, filtered, null);
    }

    static Map<String, Object> buildHistoryContext(String exportRoomId, String startEventId, String endEventId,
            boolean filtered, ZoneId zoneId) {
        java.util.Map<String, Object> botContext = new java.util.HashMap<>();
        botContext.put("startEventId", startEventId);
        botContext.put("endEventId", endEventId != null ? endEventId : startEventId);
        botContext.put("exportRoomId", exportRoomId);
        botContext.put("filtered", filtered);
        if (zoneId != null) {
            botContext.put("timezone", zoneId.getId());
        }
        return botContext;
    }

    static java.util.Map<String, Object> attachPaseoAgentId(java.util.Map<String, Object> extra, String agentId) {
        if (agentId == null || agentId.isBlank()) return extra;
        java.util.Map<String, Object> effective = extra;
        if (effective == null) {
            effective = new java.util.HashMap<>();
            threadExtraContent.set(effective);
        }
        Object ctxObj = effective.get("ai.matrixrobobot.context");
        java.util.Map<String, Object> ctx;
        if (ctxObj instanceof java.util.Map) {
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> existing = (java.util.Map<String, Object>) ctxObj;
            ctx = existing;
        } else {
            ctx = new java.util.HashMap<>();
            effective.put("ai.matrixrobobot.context", ctx);
        }
        ctx.put("paseoAgentId", agentId);
        return effective;
    }

    static String buildPaseoFollowUpPrompt(String question) {
        String q = question == null ? "" : question.trim();
        return "'" + q + "'\n\nReply only with a JSON object {\"answer\": \"...\"}.";
    }

    public void queryAI(String responseRoomId, String exportRoomId, int hours, String fromToken, String question,
            String startEventId, String endEventId, boolean forward, ZoneId zoneId, int maxMessages, String promptPrefix,
            java.util.concurrent.atomic.AtomicBoolean abortFlag, Backend preferredBackend) {
        RoomHistoryManager.EventInfo latestMsg = historyManager.getLatestMessage(exportRoomId);
        java.util.Map<String, Object> botContext = buildHistoryContext(exportRoomId, startEventId,
                latestMsg.eventId, false, zoneId);
        java.util.Map<String, Object> extra = new java.util.HashMap<>();
        extra.put("ai.matrixrobobot.context", botContext);
        threadExtraContent.set(extra);

        MatrixClient matrixClient = new MatrixClient(client, mapper, homeserver, accessToken);
        try {
            final String timeInfo;
            if (startEventId != null) {
                timeInfo = (forward ? "after " : "before ") + "message " + startEventId + " (limit "
                        + (maxMessages > 0 ? maxMessages + " messages" : hours + "h") + ")";
            } else if (maxMessages > 0) {
                timeInfo = "last " + maxMessages + " messages";
            } else {
                timeInfo = "last " + (hours > 0 ? hours + "h" : "all history");
            }

            // Send immediate status message - no interim updates, abort if gathering >15s
            String gatherMsg = "\uD83D\uDCE8 Gathering " + timeInfo + "...";
            String statusEventId = matrixClient.sendNoticeWithEventId(responseRoomId, gatherMsg);
            long gatherStart = System.currentTimeMillis();
            java.util.concurrent.atomic.AtomicBoolean gatherTimedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
            RoomHistoryManager.ProgressCallback progressCallback = (msgCount, estTokens) -> {
                if (System.currentTimeMillis() - gatherStart > GATHER_TIMEOUT_MS) {
                    gatherTimedOut.set(true);
                    if (abortFlag != null) abortFlag.set(true);
                }
            };

            RoomHistoryManager.ChatLogsResult history = fetchHistoryForQuery(exportRoomId, hours, fromToken,
                    startEventId, endEventId, forward, zoneId, maxMessages, abortFlag, progressCallback);

            long gatherElapsed = System.currentTimeMillis() - gatherStart;
            if (gatherTimedOut.get() || gatherElapsed > GATHER_TIMEOUT_MS) {
                String gatheredStr = history != null && history.logs != null ? String.valueOf(history.logs.size()) : "0";
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId,
                        gatherMsg + " Aborted: gathering took over " + (GATHER_TIMEOUT_MS / 1000) + " seconds (" + gatheredStr + " messages gathered).");
                return;
            }
            if (abortFlag != null && abortFlag.get()) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId, "Gathering aborted.");
                return;
            }

            if (history.errorMessage != null) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId, history.errorMessage);
                return;
            }
            if (!hasHistoryForAIQuery(history)) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId,
                        "No chat logs found for " + timeInfo + " in " + exportRoomId + ".");
                return;
            }

            history = prepareHistoryForQuery(responseRoomId, exportRoomId, history, abortFlag, statusEventId);
            if (!hasHistoryForAIQuery(history)) {
                return;
            }

            updateGatheredNotice(matrixClient, responseRoomId, exportRoomId, statusEventId, history, null,
                    formatRequestTokenEstimates(question, history.logs, promptPrefix));

            performAIQuery(responseRoomId, exportRoomId, history, question, promptPrefix, abortFlag, preferredBackend, null, AI_TIMEOUT_SECONDS, statusEventId, null);

        } catch (Exception e) {
            e.printStackTrace();
            matrixClient.sendMarkdownNotice(responseRoomId, "Error querying AI: " + e.getMessage());
        }
    }

    /**
     * Quality-filtered variant of queryAI that removes messages from QUALITY_FILTER_USER.
     */
    public void queryAIFiltered(String responseRoomId, String exportRoomId, int hours, String fromToken, String question,
            String startEventId, String endEventId, boolean forward, ZoneId zoneId, int maxMessages, String promptPrefix,
            java.util.concurrent.atomic.AtomicBoolean abortFlag, Backend preferredBackend) {
        RoomHistoryManager.EventInfo latestMsg = historyManager.getLatestMessage(exportRoomId);
        java.util.Map<String, Object> botContext = buildHistoryContext(exportRoomId, startEventId,
                latestMsg.eventId, true, zoneId);
        java.util.Map<String, Object> extra = new java.util.HashMap<>();
        extra.put("ai.matrixrobobot.context", botContext);
        threadExtraContent.set(extra);

        MatrixClient matrixClient = new MatrixClient(client, mapper, homeserver, accessToken);
        try {
            final String timeInfo;
            if (startEventId != null) {
                timeInfo = (forward ? "after " : "before ") + "message " + startEventId + " (limit "
                        + (maxMessages > 0 ? maxMessages + " messages" : hours + "h") + ")";
            } else if (maxMessages > 0) {
                timeInfo = "last " + maxMessages + " messages";
            } else {
                timeInfo = "last " + (hours > 0 ? hours + "h" : "all history");
            }

            String gatherMsg = "\uD83D\uDCE8 Gathering " + timeInfo + " (quality filtered)...";
            String statusEventId = matrixClient.sendNoticeWithEventId(responseRoomId, gatherMsg);
            long gatherStart = System.currentTimeMillis();
            java.util.concurrent.atomic.AtomicBoolean gatherTimedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
            RoomHistoryManager.ProgressCallback progressCallback = (msgCount, estTokens) -> {
                if (System.currentTimeMillis() - gatherStart > GATHER_TIMEOUT_MS) {
                    gatherTimedOut.set(true);
                    if (abortFlag != null) abortFlag.set(true);
                }
            };

            RoomHistoryManager.ChatLogsResult history = fetchHistoryForQuery(exportRoomId, hours, fromToken,
                    startEventId, endEventId, forward, zoneId, maxMessages, abortFlag, progressCallback);

            long gatherElapsed = System.currentTimeMillis() - gatherStart;
            if (gatherTimedOut.get() || gatherElapsed > GATHER_TIMEOUT_MS) {
                String gatheredStr = history != null && history.logs != null ? String.valueOf(history.logs.size()) : "0";
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId,
                        gatherMsg + " Aborted: gathering took over " + (GATHER_TIMEOUT_MS / 1000) + " seconds (" + gatheredStr + " messages gathered).");
                return;
            }
            if (abortFlag != null && abortFlag.get()) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId, "Gathering aborted.");
                return;
            }

            if (history.errorMessage != null) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId, history.errorMessage);
                return;
            }

            // Apply quality filter
            String rangeStartEventId = firstRangeEventId(history);
            String rangeStartLabel = firstRangeLabel(history);
            history = filterHistoryUserMessages(history, QUALITY_FILTER_USER);

            if (!hasHistoryForAIQuery(history)) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId,
                        "No chat logs found for " + timeInfo + " in " + exportRoomId + " (after quality filtering).");
                return;
            }

            history = prepareHistoryForQuery(responseRoomId, exportRoomId, history, abortFlag, statusEventId);
            if (!hasHistoryForAIQuery(history)) {
                return;
            }

            updateGatheredNotice(matrixClient, responseRoomId, exportRoomId, statusEventId, history.logs.size(),
                    rangeStartEventId, rangeStartLabel, null,
                    formatRequestTokenEstimates(question, history.logs, promptPrefix));

            performAIQuery(responseRoomId, exportRoomId, history, question, promptPrefix, abortFlag, preferredBackend, null, AI_TIMEOUT_SECONDS, statusEventId, null, true);

        } catch (Exception e) {
            e.printStackTrace();
            matrixClient.sendMarkdownNotice(responseRoomId, "Error querying AI: " + e.getMessage());
        }
    }

    protected RoomHistoryManager.ChatLogsResult fetchHistoryForQuery(String exportRoomId, int hours, String fromToken,
            String startEventId, String endEventId, boolean forward, ZoneId zoneId, int maxMessages,
            java.util.concurrent.atomic.AtomicBoolean abortFlag, RoomHistoryManager.ProgressCallback progressCallback) {
        boolean collectImages = shouldCollectImagesForBoundedHistory(hours, maxMessages, startEventId, endEventId);
        return historyManager.fetchRoomHistoryRelative(exportRoomId, hours, fromToken, startEventId, endEventId, forward, zoneId,
                maxMessages, collectImages, true, abortFlag, progressCallback);
    }

    protected RoomHistoryManager.ChatLogsResult prepareHistoryForQuery(String responseRoomId, String exportRoomId,
            RoomHistoryManager.ChatLogsResult history, java.util.concurrent.atomic.AtomicBoolean abortFlag,
            String statusEventId) {
        return history;
    }

    protected void performAIQuery(String responseRoomId, String exportRoomId, RoomHistoryManager.ChatLogsResult history,
                                String question, String promptPrefix, java.util.concurrent.atomic.AtomicBoolean abortFlag,
                                Backend preferredBackend, String forcedModel, int timeoutSeconds, String statusEventId, String footer) {
        performAIQuery(responseRoomId, exportRoomId, history, question, promptPrefix, abortFlag, preferredBackend, forcedModel, timeoutSeconds, statusEventId, footer, false, false, null, null);
    }

    protected void performAIQuery(String responseRoomId, String exportRoomId, RoomHistoryManager.ChatLogsResult history,
                                String question, String promptPrefix, java.util.concurrent.atomic.AtomicBoolean abortFlag,
                                Backend preferredBackend, String forcedModel, int timeoutSeconds, String statusEventId, String footer, boolean skipUserFilterRetry) {
        performAIQuery(responseRoomId, exportRoomId, history, question, promptPrefix, abortFlag, preferredBackend, forcedModel, timeoutSeconds, statusEventId, footer, skipUserFilterRetry, false, null, null);
    }

    /**
     * Calibrate the failing model's tokenizer family, and for unbounded !ask also
     * shrink {@code curLogs} (tail slice) so the next fallback gets a smaller prompt.
     * Always calibrates on TPM/context errors; only trims when trying a model
     * with a known restrictive limit (Groq qwen ~7k). Other failures fall
     * through untrimmed when no configured provider has a known limit.
     * Returns the rebuilt prompt when trimmed, null otherwise. Pure trim sizing via
     * TokenCalibrationManager.computeTrimmedSize.
     */
    private String calibrateAndMaybeTrim(String prompt, String errorMsg, ProviderAttempt attempt,
            List<String> curLogs, String question, String promptPrefix, boolean canTrim) {
        String model = attempt != null ? attempt.model : null;
        if (!TokenCalibrationManager.isCalibrationError(errorMsg)) return null;
        String systemPrompt = Prompts.ASK_PREFIX.equals(promptPrefix) || Prompts.DEBUGAI_PREFIX.equals(promptPrefix)
                ? null : Prompts.SYSTEM_OVERVIEW;
        TokenCalibrationManager.getInstance().recordFromError(
                prompt, errorMsg, model, systemPrompt, CHAT_FORMAT_OVERHEAD);
        if (!canTrim || curLogs.size() <= 10) return null;
        if (knownTrimLimitForAttempt(attempt) == null) return null;
        Integer actual = TokenCalibrationManager.extractActualTokensForCalibration(errorMsg);
        Integer limit = TokenCalibrationManager.extractLimitForCalibration(errorMsg);
        int newSize = TokenCalibrationManager.computeTrimmedSize(curLogs.size(), actual, limit);
        if (newSize >= curLogs.size()) return null;
        List<String> truncated = new ArrayList<>(curLogs.subList(curLogs.size() - newSize, curLogs.size()));
        curLogs.clear();
        curLogs.addAll(truncated);
        String calMsg = "Context exceeded (" + actual + "/" + limit + "). Calibrated factor ["
                + TokenCalibrationManager.familyForModel(model) + "] to "
                + String.format("%.2f", TokenCalibrationManager.getInstance().getFactor(model))
                + " and trimmed to " + newSize + " messages for next fallback...";
        System.out.println(calMsg);
        return buildPrompt(question, curLogs, promptPrefix);
    }

    /**
     * Proactively shrink {@code curLogs} to a model's known input limit before
     * trying it, so a larger gather fits a smaller fallback without waiting
     * for a TPM failure. No-op unless unbounded !ask, the attempt has a known
     * limit, and the prompt exceeds it. Sizing reuses computeTrimmedSize
     * headroom logic.
     */
    private String trimToKnownLimitIfNeeded(List<String> curLogs, String question,
            String promptPrefix, ProviderAttempt attempt, String currentPrompt, boolean canTrim) {
        if (!canTrim || curLogs.size() <= 10) return currentPrompt;
        Integer knownLimit = knownInputLimitForAttempt(attempt);
        if (knownLimit == null) return currentPrompt;
        int est = RoomHistoryManager.estimateTokens(currentPrompt, attempt.model);
        if (est <= (int) (knownLimit * TRIM_HEADROOM_RATIO)) return currentPrompt;
        int newSize = TokenCalibrationManager.computeTrimmedSize(curLogs.size(), est, knownLimit);
        if (newSize >= curLogs.size()) return currentPrompt;
        List<String> truncated = new ArrayList<>(curLogs.subList(curLogs.size() - newSize, curLogs.size()));
        curLogs.clear();
        curLogs.addAll(truncated);
        System.out.println("Proactive trim for known limit " + knownLimit + " (" + attempt.model
                + "): estimated " + est + " tokens, trimmed to " + newSize + " messages...");
        return buildPrompt(question, curLogs, promptPrefix);
    }

    /**
     * Proactively grow {@code curLogs} toward a model's known input limit
     * before trying it, so falling back to a larger budget uses the extra
     * headroom instead of leaving it empty. Re-gathers from the original token; keeps existing logs when the
     * fetch adds nothing. No-op unless unbounded !ask and the prompt is
     * already well under the attempt's limit.
     */
    private String expandToKnownLimitIfNeeded(String exportRoomId, String fromToken, List<String> curLogs,
            String question, String promptPrefix, ZoneId zoneId, ProviderAttempt attempt,
            String currentPrompt, boolean canExpand, java.util.concurrent.atomic.AtomicBoolean abortFlag) {
        if (!canExpand || zoneId == null) return currentPrompt;
        Integer knownLimit = knownInputLimitForAttempt(attempt);
        if (knownLimit == null) return currentPrompt;
        int est = RoomHistoryManager.estimateTokens(currentPrompt, attempt.model);
        if (est >= (int) (knownLimit * TRIM_HEADROOM_RATIO)) return currentPrompt;
        int baseTokens = estimateTokensConservativeForAsk(buildPrompt(question, new ArrayList<>(), promptPrefix)) + 20;
        int tokenLimit = Math.max(1000, knownLimit - baseTokens);
        RoomHistoryManager.ChatLogsResult expanded = historyManager.fetchRoomHistoryUntilLimit(
                exportRoomId, fromToken, tokenLimit, true, zoneId, true, abortFlag, null, attempt.model);
        if (expanded == null || expanded.logs == null || expanded.logs.size() <= curLogs.size()) return currentPrompt;
        curLogs.clear();
        curLogs.addAll(expanded.logs);
        System.out.println("Expanded gather for known limit " + knownLimit + " (" + attempt.model
                + "): estimated " + est + " tokens, expanded to " + curLogs.size() + " messages...");
        return buildPrompt(question, curLogs, promptPrefix);
    }

    protected void performAIQuery(String responseRoomId, String exportRoomId, RoomHistoryManager.ChatLogsResult history,
                                String question, String promptPrefix, java.util.concurrent.atomic.AtomicBoolean abortFlag,
                                Backend preferredBackend, String forcedModel, int timeoutSeconds, String statusEventId, String footer, boolean skipUserFilterRetry, boolean calibrationRetryDone,
                                String gatherFromToken, ZoneId gatherZoneId) {
        if (abortFlag != null && abortFlag.get()) return;
        MatrixClient matrixClient = new MatrixClient(client, mapper, homeserver, accessToken);

        boolean isAsk = Prompts.ASK_PREFIX.equals(promptPrefix);
        // Replies to bot carry bounded start/end eventIds (count-like) -> should fail over, not truncate
        boolean canTrimAsk = isAsk && isUnboundedAskReply();
        boolean skipSystem = isAsk || Prompts.DEBUGAI_PREFIX.equals(promptPrefix);
        // Mutable log window: starts at the chain-aware gather budget, then
        // shrinks/grows per attempt to match the model currently used.
        List<String> curLogs = new ArrayList<>(history.logs);
        String prompt = buildPrompt(question, curLogs, promptPrefix);
        final String firstEventId = history.firstEventId;
        final boolean antispamApplied = history.antispamApplied;
        List<ProviderAttempt> attempts = buildProviderAttempts(preferredBackend, forcedModel);

        // Lazy error handling: only send status message if at least one provider fails
        String batchEventId = null;
        StringBuilder accumulatedStatus = new StringBuilder();

        if (paseoClient != null && shouldUsePaseoForImages(history.imageUrls != null, history.imageUrls)) {
            try {
                String paseoPrompt = buildPrompt(question, paseoLogsWithImageHints(history), promptPrefix,
                        PASEO_IMAGE_HISTORY_INSTRUCTION);
                String systemPrompt = skipSystem ? null : Prompts.SYSTEM_OVERVIEW;
                PaseoDaemonClient.QueryResult paseoResult = AIRequestQueue.run("Paseo (" + paseoClient.provider() + ")",
                        () -> paseoClient.query(paseoPrompt, systemPrompt, List.of(), timeoutSeconds, abortFlag, null, true));
                String raw = paseoResult.answer();
                List<String> paseoLogs = history.paseoLogs != null ? history.paseoLogs : history.logs;
                List<String> paseoEventIds = history.paseoEventIds != null ? history.paseoEventIds : history.eventIds;
                raw = linkTopicTimestamps(raw, paseoLogs, paseoEventIds, exportRoomId);
                String answer = appendMessageLink(raw, exportRoomId, firstEventId, "Paseo", paseoResult.provider(),
                        paseoResult.shareUrl());
                if (footer != null && !footer.isEmpty()) answer = answer + "\n\n" + footer;
                java.util.Map<String, Object> extra = attachPaseoAgentId(threadExtraContent.get(), paseoResult.agentId());
                matrixClient.sendMarkdownWithEventId(responseRoomId, answer, extra);
                return;
            } catch (Exception e) {
                if (abortFlag != null && abortFlag.get()) return;
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    return;
                }
                String errorMsg = e.getMessage() == null ? e.toString() : e.getMessage();
                System.out.println("Paseo (" + paseoClient.provider() + ") failed: " + errorMsg);
                accumulatedStatus.append("Paseo (").append(paseoClient.provider()).append(") failed: ")
                        .append(errorMsg);
            }
        }

        if (curLogs.isEmpty() && !accumulatedStatus.isEmpty()) {
            matrixClient.sendMarkdownNotice(responseRoomId, accumulatedStatus.toString());
            return;
        }

        for (int i = 0; i < attempts.size(); i++) {
            if (abortFlag != null && abortFlag.get()) return;

            ProviderAttempt attempt = attempts.get(i);
            ProviderConfig provider = attempt.provider;
            // Unbounded !ask: fit the window to the model currently used.
            prompt = trimToKnownLimitIfNeeded(curLogs, question, promptPrefix, attempt, prompt, canTrimAsk);
            prompt = expandToKnownLimitIfNeeded(exportRoomId, gatherFromToken, curLogs, question,
                    promptPrefix, gatherZoneId, attempt, prompt, canTrimAsk, abortFlag);
            
            String answer;
            try {
                if (provider.stream) {
                    answer = fetchStreamingContent(provider, prompt, attempt.model, skipSystem, isAsk, timeoutSeconds, footer, exportRoomId, firstEventId, abortFlag);
                } else {
                    String raw = callNonStreaming(provider, prompt, attempt.model, skipSystem, isAsk, timeoutSeconds);
                    throwOnHardRefusal(raw, provider.displayName, attempt.model);
                    answer = appendMessageLink(raw, exportRoomId, firstEventId, provider.displayName, attempt.model);
                    if (footer != null && !footer.isEmpty()) answer = answer + "\n\n" + footer;
                }
                // Single error notice before AI output - no editing
                if (accumulatedStatus.length() > 0) {
                    matrixClient.sendNoticeWithEventId(responseRoomId, accumulatedStatus.toString());
                }
                matrixClient.sendMarkdownWithEventId(responseRoomId, answer, threadExtraContent.get());
                return;
            } catch (Exception e) {
                String errorMsg = e.getMessage() == null ? e.toString() : e.getMessage();
                String errorPrefix = (footer != null ? footer + ": " : "");
                System.out.println(errorPrefix + provider.displayName + " (" + attempt.model + ") failed: " + errorMsg);
                
                String failureLine = provider.noticeName + " (" + attempt.model + ") failed: " + errorMsg;
                String statusUpdate = appendStatusLine(accumulatedStatus.toString(), errorPrefix + failureLine);
                accumulatedStatus.setLength(0);
                accumulatedStatus.append(statusUpdate);
                
                // Self-calibration: estimator is entire prompt (buildPrompt with timestamps) – no assumptions/exceptions.
                // Calibrate EVERY input-TPM/context failure per model family; only trim
                // unbounded !ask when trying a known-limit model (Groq qwen 7k).
                // Bounded requests must retain all messages: no hours/startTime guards trimming.
                String trimmed = calibrateAndMaybeTrim(prompt, errorMsg, attempt, curLogs, question, promptPrefix, canTrimAsk);
                if (trimmed != null) prompt = trimmed;
                // For bounded or non-ask, or OTPM/output errors: calibrated above (or N/A), no trim – fall through to provider fallback.

                // Always allow fallback for OLLAMA_PROXY since it's not 24/7
                // Otherwise only fallback in AUTO mode and if not the last attempt
                if ((preferredBackend != Backend.AUTO && provider.backend != Backend.OLLAMA_PROXY) || i == attempts.size() - 1) {
                    if (i == attempts.size() - 1 && !antispamApplied && !skipUserFilterRetry) {
                        // All providers failed, try removing messages from specific spammy user first
                        System.out.println("All providers failed, retrying with specific user filtering...");
                        String retryNotice = accumulatedStatus.toString() + "\nAll providers failed. Removing spammer messages from specific spammy user and retrying...";
                        batchEventId = matrixClient.sendNoticeWithEventId(responseRoomId, retryNotice);
                        
                        // Create filtered history removing messages from the specific user (keeps prior trims)
                        RoomHistoryManager.ChatLogsResult filteredHistory = new RoomHistoryManager.ChatLogsResult(
                                filterUserMessages(curLogs, "@buynbadrah:mikuplushfarm.ovh"), firstEventId, history.errorMessage, false);
                        
                        // Retry with specific user filtering
                        performAIQueryWithUserFilter(responseRoomId, exportRoomId, filteredHistory, question, promptPrefix, 
                                abortFlag, preferredBackend, forcedModel, timeoutSeconds, batchEventId, footer);
                        return;
                    }
                    
                    if (batchEventId == null) {
                        batchEventId = matrixClient.sendNoticeWithEventId(responseRoomId, accumulatedStatus.toString());
                    } else {
                        matrixClient.updateNoticeMessage(responseRoomId, batchEventId, accumulatedStatus.toString());
                    }
                    RoomHistoryManager.ChatLogsResult finalHistory = new RoomHistoryManager.ChatLogsResult(
                            new ArrayList<>(curLogs), firstEventId, history.errorMessage, antispamApplied);
                    handleFinalError(responseRoomId, exportRoomId, finalHistory, question, promptPrefix, abortFlag,
                            preferredBackend, forcedModel, timeoutSeconds, batchEventId,
                            errorPrefix + provider.displayName + " (" + attempt.model + ") failed: " + errorMsg);
                    return;
                }
                // Fallback to next provider - lazy: wait till AI ready, send errors once before output (no editing)
            }
        }

    }

    /**
     * Tries to continue the Paseo session that produced a replied-to bot output.
     * Sends only the follow-up question; the session already holds the original
     * history and image context. Returns false on any failure so the caller can
     * fall back to the normal full-history query paths.
     */
    public boolean tryPaseoFollowUp(String responseRoomId, String exportRoomId, String startEventId, String endEventId,
            boolean filtered, ZoneId zoneId, String paseoAgentId, String question,
            java.util.concurrent.atomic.AtomicBoolean abortFlag) {
        if (paseoClient == null || paseoAgentId == null || paseoAgentId.isBlank()) return false;
        if (abortFlag != null && abortFlag.get()) return true;
        try {
            java.util.Map<String, Object> botContext = buildHistoryContext(exportRoomId, startEventId, endEventId,
                    filtered, zoneId);
            botContext.put("paseoAgentId", paseoAgentId);
            java.util.Map<String, Object> extra = new java.util.HashMap<>();
            extra.put("ai.matrixrobobot.context", botContext);
            threadExtraContent.set(extra);

            PaseoDaemonClient.QueryResult result = AIRequestQueue.run("Paseo (" + paseoClient.provider() + ")",
                    () -> paseoClient.query(buildPaseoFollowUpPrompt(question), null, List.of(),
                            AI_TIMEOUT_SECONDS, abortFlag, paseoAgentId));
            String answer = appendMessageLink(result.answer(), exportRoomId, startEventId, "Paseo",
                    paseoClient.provider());
            attachPaseoAgentId(threadExtraContent.get(),
                    result.agentId() != null ? result.agentId() : paseoAgentId);
            new MatrixClient(client, mapper, homeserver, accessToken)
                    .sendMarkdownWithEventId(responseRoomId, answer, threadExtraContent.get());
            return true;
        } catch (Exception e) {
            if (abortFlag != null && abortFlag.get()) return true;
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                return true;
            }
            System.out.println("Paseo follow-up (" + paseoClient.provider() + ") failed for agent "
                    + paseoAgentId + ": " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            return false;
        }
    }

    private void performAIQueryWithUserFilter(String responseRoomId, String exportRoomId, RoomHistoryManager.ChatLogsResult history,
            String question, String promptPrefix, java.util.concurrent.atomic.AtomicBoolean abortFlag,
            Backend preferredBackend, String forcedModel, int timeoutSeconds, String statusEventId, 
            String footer) {
        if (abortFlag != null && abortFlag.get()) return;
        MatrixClient matrixClient = new MatrixClient(client, mapper, homeserver, accessToken);

        boolean isAsk = Prompts.ASK_PREFIX.equals(promptPrefix);
        boolean skipSystem = isAsk || Prompts.DEBUGAI_PREFIX.equals(promptPrefix);
        boolean canTrimAsk = isAsk && isUnboundedAskReply();

        List<String> curLogs = new ArrayList<>(history.logs);
        String prompt = buildPrompt(question, curLogs, promptPrefix);
        final String firstEventId = history.firstEventId;
        List<ProviderAttempt> attempts = buildProviderAttempts(preferredBackend, forcedModel);

        // Lazy error handling: only send status if failures occur
        String batchEventId = null;
        StringBuilder accumulatedStatus = new StringBuilder();

        for (int i = 0; i < attempts.size(); i++) {
            if (abortFlag != null && abortFlag.get()) return;

            ProviderAttempt attempt = attempts.get(i);
            ProviderConfig provider = attempt.provider;
            prompt = trimToKnownLimitIfNeeded(curLogs, question, promptPrefix, attempt, prompt, canTrimAsk);
            
            String answer;
            try {
                if (provider.stream) {
                    answer = fetchStreamingContent(provider, prompt, attempt.model, skipSystem, isAsk, timeoutSeconds, footer, exportRoomId, firstEventId, abortFlag);
                } else {
                    String raw = callNonStreaming(provider, prompt, attempt.model, skipSystem, isAsk, timeoutSeconds);
                    throwOnHardRefusal(raw, provider.displayName, attempt.model);
                    answer = appendMessageLink(raw, exportRoomId, firstEventId, provider.displayName, attempt.model);
                    if (footer != null && !footer.isEmpty()) answer = answer + "\n\n" + footer;
                }
                // Single error notice before AI output - no editing
                if (accumulatedStatus.length() > 0) {
                    matrixClient.sendNoticeWithEventId(responseRoomId, accumulatedStatus.toString());
                }
                matrixClient.sendMarkdownWithEventId(responseRoomId, answer, threadExtraContent.get());
                return;
            } catch (Exception e) {
                String errorMsg = e.getMessage() == null ? e.toString() : e.getMessage();
                String errorPrefix = (footer != null ? footer + ": " : "");
                System.out.println(errorPrefix + provider.displayName + " (" + attempt.model + ") failed: " + errorMsg);
                
                String failureLine = provider.noticeName + " (" + attempt.model + ") failed: " + errorMsg;
                String statusUpdate = appendStatusLine(accumulatedStatus.toString(), errorPrefix + failureLine);
                accumulatedStatus.setLength(0);
                accumulatedStatus.append(statusUpdate);
                // Calibrate per model family on any TPM/context error; trim only known-limit attempts.
                String trimmed = calibrateAndMaybeTrim(prompt, errorMsg, attempt, curLogs, question, promptPrefix, canTrimAsk);
                if (trimmed != null) prompt = trimmed;
                
                // Always allow fallback for OLLAMA_PROXY since it's not 24/7
                // Otherwise only fallback in AUTO mode and if not the last attempt
                if ((preferredBackend != Backend.AUTO && provider.backend != Backend.OLLAMA_PROXY) || i == attempts.size() - 1) {
                    if (i == attempts.size() - 1) {
                        // All providers failed after user filtering, try with antispam filtering
                        System.out.println("All providers failed after user filtering, retrying with antispam filtering...");
                        String retryNotice = accumulatedStatus.toString() + "\nAll providers failed. Applying antispam filtering and retrying...";
                        batchEventId = matrixClient.sendNoticeWithEventId(responseRoomId, retryNotice);
                        
                        // Create filtered history - antispam will be applied by performAIQueryWithAntispam
                        RoomHistoryManager.ChatLogsResult filteredHistory = new RoomHistoryManager.ChatLogsResult(
                                new ArrayList<>(curLogs), firstEventId, history.errorMessage, false);
                        
                        // Retry with antispam filtering
                        performAIQueryWithAntispam(responseRoomId, exportRoomId, filteredHistory, question, promptPrefix, 
                                abortFlag, preferredBackend, forcedModel, timeoutSeconds, batchEventId, footer);
                        return;
                    }
                    
                    if (batchEventId == null) {
                        batchEventId = matrixClient.sendNoticeWithEventId(responseRoomId, accumulatedStatus.toString());
                    } else {
                        matrixClient.updateNoticeMessage(responseRoomId, batchEventId, accumulatedStatus.toString());
                    }
                    RoomHistoryManager.ChatLogsResult trimmedUserFilterHistory = new RoomHistoryManager.ChatLogsResult(
                            new ArrayList<>(curLogs), firstEventId, history.errorMessage, history.antispamApplied);
                    handleFinalError(responseRoomId, exportRoomId, trimmedUserFilterHistory, question, promptPrefix, abortFlag,
                            preferredBackend, forcedModel, timeoutSeconds, batchEventId,
                            errorPrefix + provider.displayName + " (" + attempt.model + ") failed: " + errorMsg);
                    return;
                }
                // Fallback to next provider - lazy: wait till AI ready, send errors once before output (no editing)
            }
        }

    }

    private void performAIQueryWithAntispam(String responseRoomId, String exportRoomId, RoomHistoryManager.ChatLogsResult history,
                                        String question, String promptPrefix, java.util.concurrent.atomic.AtomicBoolean abortFlag,
                                        Backend preferredBackend, String forcedModel, int timeoutSeconds, String statusEventId, 
                                        String footer) {
        if (abortFlag != null && abortFlag.get()) return;
        MatrixClient matrixClient = new MatrixClient(client, mapper, homeserver, accessToken);

        boolean isAsk = Prompts.ASK_PREFIX.equals(promptPrefix);
        boolean skipSystem = isAsk || Prompts.DEBUGAI_PREFIX.equals(promptPrefix);
        
        // Apply antispam filtering to logs if not already applied
        List<String> curLogs;
        if (history.antispamApplied) {
            curLogs = new ArrayList<>(history.logs);
        } else {
            curLogs = new ArrayList<>(AntispamFilter.applyAllFilters(history.logs));
        }
        RoomHistoryManager.ChatLogsResult filteredHistory = new RoomHistoryManager.ChatLogsResult(
                curLogs, history.firstEventId, history.errorMessage, true);
        boolean canTrimAsk = isAsk && isUnboundedAskReply();

        String prompt = buildPrompt(question, curLogs, promptPrefix);
        List<ProviderAttempt> attempts = buildProviderAttempts(preferredBackend, forcedModel);

        // Lazy error handling: only send status if failures occur
        String batchEventId = null;
        StringBuilder accumulatedStatus = new StringBuilder();

        for (int i = 0; i < attempts.size(); i++) {
            if (abortFlag != null && abortFlag.get()) return;

            ProviderAttempt attempt = attempts.get(i);
            ProviderConfig provider = attempt.provider;
            int sizeBeforeTrim = curLogs.size();
            prompt = trimToKnownLimitIfNeeded(curLogs, question, promptPrefix, attempt, prompt, canTrimAsk);
            if (curLogs.size() != sizeBeforeTrim) {
                filteredHistory = new RoomHistoryManager.ChatLogsResult(
                        new ArrayList<>(curLogs), filteredHistory.firstEventId, filteredHistory.errorMessage, true);
            }
            
            String answer;
            try {
                if (provider.stream) {
                    answer = fetchStreamingContent(provider, prompt, attempt.model, skipSystem, isAsk, timeoutSeconds, footer, exportRoomId, filteredHistory.firstEventId, abortFlag);
                } else {
                    String raw = callNonStreaming(provider, prompt, attempt.model, skipSystem, isAsk, timeoutSeconds);
                    throwOnHardRefusal(raw, provider.displayName, attempt.model);
                    answer = appendMessageLink(raw, exportRoomId, filteredHistory.firstEventId, provider.displayName, attempt.model);
                    if (footer != null && !footer.isEmpty()) answer = answer + "\n\n" + footer;
                }
                if (accumulatedStatus.length() > 0) {
                    matrixClient.sendNoticeWithEventId(responseRoomId, accumulatedStatus.toString());
                }
                matrixClient.sendMarkdownWithEventId(responseRoomId, answer, threadExtraContent.get());
                return;
            } catch (Exception e) {
                String errorMsg = e.getMessage() == null ? e.toString() : e.getMessage();
                String errorPrefix = (footer != null ? footer + ": " : "");
                System.out.println(errorPrefix + provider.displayName + " (" + attempt.model + ") failed: " + errorMsg);
                
                String failureLine = provider.noticeName + " (" + attempt.model + ") failed: " + errorMsg;
                String statusUpdate = appendStatusLine(accumulatedStatus.toString(), errorPrefix + failureLine);
                accumulatedStatus.setLength(0);
                accumulatedStatus.append(statusUpdate);
                // Calibrate per model family; trim only known-limit attempts like the main path.
                String trimmed = calibrateAndMaybeTrim(prompt, errorMsg, attempt, curLogs, question, promptPrefix, canTrimAsk);
                if (trimmed != null) {
                    prompt = trimmed;
                    filteredHistory = new RoomHistoryManager.ChatLogsResult(
                            new ArrayList<>(curLogs), filteredHistory.firstEventId, filteredHistory.errorMessage, true);
                }
                
                // For antispam retry, if any provider fails, we consider it final since we already applied filtering
                if (i == attempts.size() - 1) {
                    if (batchEventId == null) {
                        batchEventId = matrixClient.sendNoticeWithEventId(responseRoomId, accumulatedStatus.toString());
                    } else {
                        matrixClient.updateNoticeMessage(responseRoomId, batchEventId, accumulatedStatus.toString());
                    }
                    handleFinalError(responseRoomId, exportRoomId, filteredHistory, question, promptPrefix, abortFlag,
                            preferredBackend, forcedModel, timeoutSeconds, batchEventId,
                            errorPrefix + provider.displayName + " (" + attempt.model + ") failed: " + errorMsg);
                    return;
                }
                
                // Always allow fallback for OLLAMA_PROXY since it's not 24/7
                if (preferredBackend != Backend.AUTO && provider.backend != Backend.OLLAMA_PROXY) {
                    if (batchEventId == null) {
                        batchEventId = matrixClient.sendNoticeWithEventId(responseRoomId, accumulatedStatus.toString());
                    } else {
                        matrixClient.updateNoticeMessage(responseRoomId, batchEventId, accumulatedStatus.toString());
                    }
                    handleFinalError(responseRoomId, exportRoomId, filteredHistory, question, promptPrefix, abortFlag,
                            preferredBackend, forcedModel, timeoutSeconds, batchEventId,
                            errorPrefix + provider.displayName + " (" + attempt.model + ") failed: " + errorMsg);
                    return;
                }
                // Fallback to next provider - lazy: wait till AI ready, send errors once before output (no editing)
            }
        }

    }

    static String appendStatusLine(String existingStatus, String newLine) {
        if (newLine == null || newLine.isBlank()) {
            return existingStatus == null ? "" : existingStatus;
        }
        if (existingStatus == null || existingStatus.isBlank()) {
            return newLine;
        }
        return existingStatus + "\n" + newLine;
    }

    private void sendBatchedUpdate(MatrixClient matrixClient, String roomId, String eventId, String status) {
        if (eventId == null || eventId.isEmpty()) return;
        matrixClient.updateNoticeMessage(roomId, eventId, status);
    }

    static final List<Backend> AUTO_PROVIDER_ORDER = List.of(
            Backend.GROQ, Backend.OLLAMA_PROXY,
            Backend.FREELLM, Backend.CEREBRAS, Backend.GEMINI, Backend.MISTRAL, Backend.CLOUDFLARE,
            Backend.ZAI, Backend.SAMBANOVA, Backend.OPENROUTER, Backend.OLLAMA_CLOUD);

    private List<ProviderAttempt> buildProviderAttempts(Backend preferredBackend, String forcedModel) {
        List<ProviderAttempt> attempts = new ArrayList<>();
        for (Backend backend : AUTO_PROVIDER_ORDER) {
            if (preferredBackend != Backend.AUTO && preferredBackend != backend) {
                continue;
            }

            ProviderConfig provider = getProviderConfig(backend);
            if (provider == null || provider.apiKey == null || provider.apiKey.isEmpty()) {
                continue;
            }

            // Skip Cerebras entirely if no models are configured.
            if (backend == Backend.CEREBRAS && cerebrasModels.isEmpty()) {
                continue;
            }

            if (preferredBackend == backend && forcedModel != null) {
                attempts.add(new ProviderAttempt(provider, forcedModel));
                continue;
            }

            if (backend == Backend.CEREBRAS) {
                for (String model : cerebrasModels) {
                    attempts.add(new ProviderAttempt(provider, model));
                }
            } else if (backend == Backend.GROQ) {
                for (String model : groqModels) {
                    attempts.add(new ProviderAttempt(provider, model));
                }
            } else if (backend == Backend.OPENROUTER) {
                // For OpenRouter, prefer sending full models array so OpenRouter can use native fallback.
                // Use a joined string for display, actual request will use models list.
                String displayModel = String.join(",", openrouterModels);
                attempts.add(new ProviderAttempt(provider, displayModel));
            } else if (backend == Backend.FREELLM) {
                for (String model : freeLlmModels) {
                    attempts.add(new ProviderAttempt(provider, model));
                }
            } else if (backend == Backend.OLLAMA_PROXY) {
                for (String model : ollamaProxyModels) {
                    attempts.add(new ProviderAttempt(provider, model));
                }
            } else if (backend == Backend.GEMINI) {
                for (String model : extra.geminiModels) {
                    attempts.add(new ProviderAttempt(provider, model));
                }
            } else if (backend == Backend.MISTRAL) {
                for (String model : extra.mistralModels) {
                    attempts.add(new ProviderAttempt(provider, model));
                }
            } else if (backend == Backend.ZAI) {
                for (String model : extra.zaiModels) {
                    attempts.add(new ProviderAttempt(provider, model));
                }
            } else if (backend == Backend.CLOUDFLARE || backend == Backend.OLLAMA_CLOUD) {
                // Cloudflare Workers AI and Ollama Cloud track usage across the whole account rather
                // than per model, so shuffle the model order on every query to spread the load.
                List<String> shuffled;
                if (backend == Backend.CLOUDFLARE) {
                    shuffled = new ArrayList<>(extra.cloudflareModels);
                    java.util.Collections.shuffle(shuffled, random);
                } else {
                    shuffled = orderOllamaModels(extra.ollamaModels, random);
                }
                for (String model : shuffled) {
                    attempts.add(new ProviderAttempt(provider, model));
                }
            } else if (backend == Backend.SAMBANOVA) {
                for (String model : extra.sambaNovaModels) {
                    attempts.add(new ProviderAttempt(provider, model));
                }
            }
        }
        return attempts;
    }

    private ProviderConfig getProviderConfig(Backend backend) {
        switch (backend) {
            case CEREBRAS:
                return new ProviderConfig(Backend.CEREBRAS, "Cerebras", "Cerebras", "CEREBRAS_API_KEY",
                        cerebrasApiKey, "https://api.cerebras.ai/v1/chat/completions", false, Map.of(), Map.of());
            case GROQ:
                return new ProviderConfig(Backend.GROQ, "Groq", "Groq", "GROQ_API_KEY", groqApiKey,
                        "https://api.groq.com/openai/v1/chat/completions", true, Map.of(), Map.of());
            case OPENROUTER:
                return new ProviderConfig(Backend.OPENROUTER, "OpenRouter", "OpenRouter", "OPENROUTER_API_KEY",
                        openrouterApiKey, "https://openrouter.ai/api/v1/chat/completions", true,
                        Map.of(
                                "HTTP-Referer", "https://github.com/MLG-SERBUR/matrix-robobot",
                                "X-Title", "Matrix Robobot"),
                        Map.of());
            case FREELLM:
                return new ProviderConfig(Backend.FREELLM, "FreeLLM", "FreeLLM", "FREELLM_API_KEY",
                        freeLlmApiKey, "http://localhost:3001/v1/chat/completions", true, Map.of(), Map.of());
            case OLLAMA_PROXY:
                return new ProviderConfig(Backend.OLLAMA_PROXY, "OllamaProxy", "Ollama Proxy", "OLLAMA_PROXY_API_KEY",
                        ollamaProxyApiKey, ollamaProxyUrl, true, Map.of(), Map.of());
            case GEMINI:
                return new ProviderConfig(Backend.GEMINI, "Gemini", "Gemini", "GEMINI_API_KEY", extra.geminiApiKey,
                        "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", false,
                        Map.of(), Map.of());
            case MISTRAL:
                return new ProviderConfig(Backend.MISTRAL, "Mistral", "Mistral", "MISTRAL_API_KEY", extra.mistralApiKey,
                        "https://api.mistral.ai/v1/chat/completions", false, Map.of(), Map.of());
            case ZAI:
                return new ProviderConfig(Backend.ZAI, "ZAI", "Z.AI", "ZAI_API_KEY", extra.zaiApiKey,
                        "https://api.z.ai/api/paas/v4/chat/completions", false, Map.of(), Map.of());
            case CLOUDFLARE:
                if (extra.cloudflareAccountId == null || extra.cloudflareAccountId.isEmpty()) {
                    return null;
                }
                return new ProviderConfig(Backend.CLOUDFLARE, "Cloudflare", "Cloudflare", "CLOUDFLARE_API_KEY",
                        extra.cloudflareApiKey,
                        "https://api.cloudflare.com/client/v4/accounts/" + extra.cloudflareAccountId
                                + "/ai/v1/chat/completions",
                        false, Map.of(), Map.of());
            case OLLAMA_CLOUD:
                return new ProviderConfig(Backend.OLLAMA_CLOUD, "OllamaCloud", "Ollama Cloud", "OLLAMA_API_KEY",
                        extra.ollamaApiKey, "https://ollama.com/v1/chat/completions", false, Map.of(), Map.of());
            case SAMBANOVA:
                return new ProviderConfig(Backend.SAMBANOVA, "SambaNova", "SambaNova", "SAMBANOVA_API_KEY",
                        extra.sambaNovaApiKey, "https://api.sambanova.ai/v1/chat/completions", false,
                        Map.of(), Map.of());
            default:
                return null;
        }
    }

    private String selectModel(Backend backend, Backend preferredBackend, String forcedModel) {
        // This is no longer used by buildProviderAttempts, but keeping for compatibility if needed.
        if (preferredBackend == backend && forcedModel != null) {
            return forcedModel;
        }

        switch (backend) {
            case CEREBRAS:
                return cerebrasModels.isEmpty() ? "unknown-model" : cerebrasModels.get(0);
            case GROQ:
                return groqModels.get(0);
            case OPENROUTER:
                return openrouterModels.get(0);
            case FREELLM:
                return freeLlmModels.get(0);
            case OLLAMA_PROXY:
                return ollamaProxyModels.get(0);
            case GEMINI:
                return extra.geminiModels.get(0);
            case MISTRAL:
                return extra.mistralModels.get(0);
            case ZAI:
                return extra.zaiModels.get(0);
            case CLOUDFLARE:
                return getRandomModel(extra.cloudflareModels);
            case OLLAMA_CLOUD:
                return getRandomModel(extra.ollamaModels);
            case SAMBANOVA:
                return extra.sambaNovaModels.get(0);
            default:
                return "unknown-model";
        }
    }

    
    protected String callOpenRouterStreamingToEvent(String prompt, String model, boolean skipSystem, String responseRoomId,
            String[] eventIdHolder, String footer, int timeoutSeconds, java.util.concurrent.atomic.AtomicBoolean abortFlag,
            boolean useNotice, String exportRoomId, String firstEventId) throws Exception {
        return callStreamingToEvent(getProviderConfig(Backend.OPENROUTER), prompt, model, skipSystem, false, responseRoomId,
                eventIdHolder, footer, timeoutSeconds, abortFlag, useNotice, exportRoomId, firstEventId);
    }



    protected void handleFinalError(String responseRoomId, String exportRoomId, RoomHistoryManager.ChatLogsResult history,
                                    String question, String promptPrefix, java.util.concurrent.atomic.AtomicBoolean abortFlag,
                                    Backend preferredBackend, String forcedModel, int timeoutSeconds, String statusEventId, String errorMsg) {
    }



    protected String callGroq(String prompt, String model, boolean skipSystem, String responseRoomId, String exportRoomId, String firstEventId, int timeoutSeconds, java.util.concurrent.atomic.AtomicBoolean abortFlag, String footer) throws Exception {
        return callStreaming(getProviderConfig(Backend.GROQ), prompt, model, skipSystem, false, responseRoomId, exportRoomId,
                firstEventId, timeoutSeconds, abortFlag, footer);
    }

    protected String callGroqStreamingToEvent(String prompt, String model, boolean skipSystem, String responseRoomId,
            String[] eventIdHolder, String footer, int timeoutSeconds, java.util.concurrent.atomic.AtomicBoolean abortFlag,
            boolean useNotice, String exportRoomId, String firstEventId) throws Exception {
        return callStreamingToEvent(getProviderConfig(Backend.GROQ), prompt, model, skipSystem, false, responseRoomId,
                eventIdHolder, footer, timeoutSeconds, abortFlag, useNotice, exportRoomId, firstEventId);
    }

    private String callStreaming(ProviderConfig provider, String prompt, String model, boolean skipSystem,
            boolean isAsk, String responseRoomId, String exportRoomId, String firstEventId, int timeoutSeconds,
            java.util.concurrent.atomic.AtomicBoolean abortFlag, String footer) throws Exception {
        HttpRequest request = buildChatCompletionRequest(provider, prompt, model, skipSystem, isAsk, true, timeoutSeconds);
        return AIRequestQueue.run(provider.displayName + " (" + model + ") streaming",
                () -> streamProviderResponse(request, responseRoomId, exportRoomId, firstEventId, provider.displayName,
                        abortFlag, footer));
    }

    private String callStreamingToEvent(ProviderConfig provider, String prompt, String model, boolean skipSystem,
            boolean isAsk, String responseRoomId, String[] eventIdHolder, String footer, int timeoutSeconds,
            java.util.concurrent.atomic.AtomicBoolean abortFlag, boolean useNotice, String exportRoomId,
            String firstEventId) throws Exception {
        HttpRequest request = buildChatCompletionRequest(provider, prompt, model, skipSystem, isAsk, true, timeoutSeconds);
        return AIRequestQueue.run(provider.displayName + " (" + model + ") streaming",
                () -> streamProviderResponseToEvent(request, responseRoomId, eventIdHolder, provider.displayName,
                        abortFlag, footer, useNotice, exportRoomId, firstEventId));
    }


    protected String streamProviderResponse(HttpRequest request, String responseRoomId, String exportRoomId, String firstEventId, String aiName, java.util.concurrent.atomic.AtomicBoolean abortFlag, String footer) throws Exception {
        String[] eventIdHolder = new String[]{null};
        return streamProviderResponseToEvent(request, responseRoomId, eventIdHolder, aiName, abortFlag, footer, true,
                exportRoomId, firstEventId);
    }

    protected String streamProviderResponseToEvent(HttpRequest request, String responseRoomId, String[] eventIdHolder,
            String aiName, java.util.concurrent.atomic.AtomicBoolean abortFlag, String footer, boolean useNotice,
            String exportRoomId, String firstEventId) throws Exception {
        MatrixClient matrixClient = new MatrixClient(client, mapper, homeserver, accessToken);

        StringBuilder reasoning = new StringBuilder();
        StringBuilder responseContent = new StringBuilder();
        String actualModel = null;
        long lastUpdate = System.currentTimeMillis();
        final long startTime = System.currentTimeMillis();

        int updateCount = 0;
        String[] clockFaces = {"🕛", "🕧", "🕐", "🕜", "🕑", "🕝", "🕒", "🕞", "🕓", "🕟", "🕔", "🕠", "🕕", "🕡", "🕖", "🕢", "🕗", "🕣", "🕘", "🕤", "🕙", "🕥", "🕚", "🕦"};

        int lineCount = 0;
        boolean gotDone = false;
        boolean sentAsNotice = false;

        try {
            System.out.println("Starting " + aiName + " streaming request...");
            HttpResponse<java.util.stream.Stream<String>> response = client.send(request, HttpResponse.BodyHandlers.ofLines());

            if (response.statusCode() != 200) {
                String errorBody = response.body().collect(java.util.stream.Collectors.joining("\n"));
                throw new Exception("HTTP " + response.statusCode() + ": " + errorBody);
            }

            try (java.util.stream.Stream<String> lines = response.body()) {
                java.util.Iterator<String> it = lines.iterator();
                while (it.hasNext()) {
                    if (abortFlag != null && abortFlag.get()) {
                        System.out.println(aiName + " streaming aborted by flag.");
                        break;
                    }
                    String line = it.next();
                    lineCount = lineCount + 1;
                    String data = line.trim();
                    if (data.isEmpty()) continue;

                    String json = null;
                    if (data.startsWith("data:") && !data.contains("[DONE]")) {
                        json = data.substring(5).trim();
                    } else if (data.startsWith("{")) {
                        json = data;
                    }

                    if (json != null && !json.isEmpty()) {
                        JsonNode node = mapper.readTree(json);
                        if (node.has("error")) {
                            JsonNode errorNode = node.get("error");
                            String code = "200";
                            if (errorNode.has("status_code")) code = errorNode.get("status_code").asText();
                            else if (errorNode.has("statusCode")) code = errorNode.get("statusCode").asText();
                            throw new Exception("Status: " + code + " Body: " + errorNode.toString());
                        }
                        
                        if (node.has("model") && (actualModel == null || actualModel.isEmpty())) {
                            actualModel = node.get("model").asText();
                        }

                        // Handle Ollama native format
                        if (node.has("message")) {
                            JsonNode message = node.get("message");
                            if (message.has("content")) {
                                responseContent.append(message.get("content").asText());
                            }
                        } 
                        // Handle OpenAI-compatible format
                        else if (node.has("choices")) {
                            JsonNode choices = node.path("choices");
                            if (choices.isArray() && choices.size() > 0) {
                                JsonNode delta = choices.get(0).path("delta");
                                if (delta.has("content")) {
                                    responseContent.append(delta.get("content").asText());
                                } else if (delta.has("reasoning")) {
                                    reasoning.append(delta.get("reasoning").asText());
                                } else if (delta.has("reasoning_content")) {
                                    reasoning.append(delta.get("reasoning_content").asText());
                                }
                            }
                        }

                        // Check if Ollama is done
                        if (node.has("done") && node.get("done").asBoolean()) {
                            gotDone = true;
                        }

                        long now = System.currentTimeMillis();
                        if ((responseContent.length() > 0 || reasoning.length() > 0) && now - lastUpdate > 10000) {
                            lastUpdate = now;
                            String rendered = buildStreamingOutput(reasoning, responseContent, footer, clockFaces, updateCount++, startTime);
                            boolean isThinkingOnly = reasoning.length() > 0 && responseContent.length() == 0;
                            if (eventIdHolder[0] == null) {
                                sentAsNotice = !isThinkingOnly && useNotice;
                                Map<String, Object> extra = threadExtraContent.get();
                                eventIdHolder[0] = isThinkingOnly
                                        ? matrixClient.sendMarkdownWithEventId(responseRoomId, rendered, extra)
                                        : (useNotice
                                        ? matrixClient.sendMarkdownNoticeWithEventId(responseRoomId, rendered)
                                        : matrixClient.sendMarkdownWithEventId(responseRoomId, rendered, extra));
                            } else {
                                if (sentAsNotice) {
                                    matrixClient.updateMarkdownNoticeMessage(responseRoomId, eventIdHolder[0], rendered);
                                } else {
                                    matrixClient.updateMarkdownMessage(responseRoomId, eventIdHolder[0], rendered);
                                }
                            }
                        }
                    } else if (data.contains("[DONE]")) {
                        System.out.println(aiName + " streaming finished normally ([DONE] received).");
                        gotDone = true;
                        break;
                    }
                    
                    if (gotDone) break;
                }
            }
        } catch (Exception e) {
            System.err.println("Error during " + aiName + " streaming call: " + e.getMessage());
            e.printStackTrace();
            throw new Exception(e.getMessage(), e);
        }

        if (responseContent.length() == 0 && reasoning.length() == 0) {
            String details = (lineCount == 0) ? "No SSE data received" : 
                           (gotDone ? "Stream ended with [DONE] but no content" : "Stream incomplete, no [DONE] received");
            throw new Exception(aiName + " error: " + details + ".");
        }

        throwOnHardRefusal(responseContent.toString(), aiName, actualModel);

        String finalOutput;
        if (responseContent.toString().trim().isEmpty()) {
            if (reasoning.length() > 0) {
                String trimmed = trimReasoning(reasoning.toString());
                finalOutput = "> " + trimmed.replace("\n", "\n> ") + "\n\n**" + aiName + ": No final response was generated.**";
            } else {
                finalOutput = "**" + aiName + " Error: No final response was generated.**";
            }
        } else {
            finalOutput = responseContent.toString();
        }

        if (finalOutput.length() > 16000) {
            finalOutput = finalOutput.substring(0, 15900) + "... [TRUNCATED]";
        }

        if (footer != null && !footer.isEmpty()) {
            finalOutput = finalOutput + "\n\n" + footer;
        }

        finalOutput = appendMessageLink(finalOutput, exportRoomId, firstEventId, aiName, actualModel);

        if (eventIdHolder[0] == null) {
            Map<String, Object> extra = threadExtraContent.get();
            eventIdHolder[0] = useNotice
                ? matrixClient.sendMarkdownNoticeWithEventId(responseRoomId, finalOutput)
                : matrixClient.sendMarkdownWithEventId(responseRoomId, finalOutput, extra);
        } else {
            if (sentAsNotice) {
                matrixClient.updateMarkdownNoticeMessage(responseRoomId, eventIdHolder[0], finalOutput);
            } else {
                matrixClient.updateMarkdownMessage(responseRoomId, eventIdHolder[0], finalOutput);
            }
        }
        return finalOutput;
    }

    /**
     * Fetch streaming AI response without sending/updating Matrix messages.
     * Used so provider errors can be sent as a single notice *before* AI output,
     * without per-failure editing.
     */
    private String fetchStreamingContent(ProviderConfig provider, String prompt, String model,
            boolean skipSystem, boolean isAsk, int timeoutSeconds, String footer,
            String exportRoomId, String firstEventId, java.util.concurrent.atomic.AtomicBoolean abortFlag) throws Exception {
        HttpRequest request = buildChatCompletionRequest(provider, prompt, model, skipSystem, isAsk, true, timeoutSeconds);
        return AIRequestQueue.run(provider.displayName + " (" + model + ") streaming", () -> {
            StringBuilder reasoning = new StringBuilder();
            StringBuilder responseContent = new StringBuilder();
            String actualModel = null;
            Integer actualInputTokens = null;
            int lineCount = 0;
            boolean gotDone = false;
            try {
                System.out.println("Starting " + provider.displayName + " (" + model + ") streaming fetch...");
                HttpResponse<java.util.stream.Stream<String>> response = client.send(request, HttpResponse.BodyHandlers.ofLines());
                if (response.statusCode() != 200) {
                    String errorBody = response.body().collect(java.util.stream.Collectors.joining("\n"));
                    throw new Exception("HTTP " + response.statusCode() + ": " + errorBody);
                }
                try (java.util.stream.Stream<String> lines = response.body()) {
                    java.util.Iterator<String> it = lines.iterator();
                    while (it.hasNext()) {
                        if (abortFlag != null && abortFlag.get()) {
                            System.out.println(provider.displayName + " streaming aborted by flag.");
                            break;
                        }
                        String line = it.next();
                        lineCount = lineCount + 1;
                        String data = line.trim();
                        if (data.isEmpty()) continue;
                        String json = null;
                        if (data.startsWith("data:") && !data.contains("[DONE]")) {
                            json = data.substring(5).trim();
                        } else if (data.startsWith("{")) {
                            json = data;
                        }
                        if (json != null && !json.isEmpty()) {
                            JsonNode node = mapper.readTree(json);
                            if (node.has("error")) {
                                JsonNode errorNode = node.get("error");
                                String code = "200";
                                if (errorNode.has("status_code")) code = errorNode.get("status_code").asText();
                                else if (errorNode.has("statusCode")) code = errorNode.get("statusCode").asText();
                                throw new Exception("Status: " + code + " Body: " + errorNode.toString());
                            }
                            if (node.has("model") && (actualModel == null || actualModel.isEmpty())) {
                                actualModel = node.get("model").asText();
                            }
                            Integer usageTokens = reportedInputTokens(node);
                            if (usageTokens != null) actualInputTokens = usageTokens;
                            if (node.has("message")) {
                                JsonNode message = node.get("message");
                                if (message.has("content")) {
                                    responseContent.append(message.get("content").asText());
                                }
                            } else if (node.has("choices")) {
                                JsonNode choices = node.path("choices");
                                if (choices.isArray() && choices.size() > 0) {
                                    JsonNode delta = choices.get(0).path("delta");
                                    if (delta.has("content")) {
                                        responseContent.append(delta.get("content").asText());
                                    } else if (delta.has("reasoning")) {
                                        reasoning.append(delta.get("reasoning").asText());
                                    } else if (delta.has("reasoning_content")) {
                                        reasoning.append(delta.get("reasoning_content").asText());
                                    }
                                }
                            }
                            if (node.has("done") && node.get("done").asBoolean()) {
                                gotDone = true;
                            }
                        } else if (data.contains("[DONE]")) {
                            System.out.println(provider.displayName + " streaming finished normally ([DONE] received).");
                            gotDone = true;
                            break;
                        }
                        if (gotDone) break;
                    }
                }
            } catch (Exception e) {
                System.err.println("Error during " + provider.displayName + " streaming fetch: " + e.getMessage());
                e.printStackTrace();
                throw new Exception(e.getMessage(), e);
            }
            if (responseContent.length() == 0 && reasoning.length() == 0) {
                String details = (lineCount == 0) ? "No SSE data received" :
                               (gotDone ? "Stream ended with [DONE] but no content" : "Stream incomplete, no [DONE] received");
                throw new Exception(provider.displayName + " error: " + details + ".");
            }
            throwOnHardRefusal(responseContent.toString(), provider.displayName, model != null ? model : actualModel);
            if (actualInputTokens != null) {
                TokenCalibrationManager.getInstance().recordFromUsage(
                        prompt, actualInputTokens, actualModel != null ? actualModel : model,
                        systemPromptForRequest(skipSystem, isAsk), CHAT_FORMAT_OVERHEAD);
            }
            String finalOutput;
            if (responseContent.toString().trim().isEmpty()) {
                if (reasoning.length() > 0) {
                    String trimmed = trimReasoning(reasoning.toString());
                    finalOutput = "> " + trimmed.replace("\n", "\n> ") + "\n\n**" + provider.displayName + ": No final response was generated.**";
                } else {
                    finalOutput = "**" + provider.displayName + " Error: No final response was generated.**";
                }
            } else {
                finalOutput = responseContent.toString();
            }
            if (finalOutput.length() > 16000) {
                finalOutput = finalOutput.substring(0, 15900) + "... [TRUNCATED]";
            }
            if (footer != null && !footer.isEmpty()) {
                finalOutput = finalOutput + "\n\n" + footer;
            }
            finalOutput = appendMessageLink(finalOutput, exportRoomId, firstEventId, provider.displayName, actualModel);
            return finalOutput;
        });
    }

    public void queryAIUnread(String responseRoomId, String exportRoomId, String sender, ZoneId zoneId,
            String question, String promptPrefix, java.util.concurrent.atomic.AtomicBoolean abortFlag,
            String startEventId) {
        RoomHistoryManager.EventInfo latestMsg = historyManager.getLatestMessage(exportRoomId);
        java.util.Map<String, Object> botContext = buildHistoryContext(exportRoomId, startEventId,
                latestMsg.eventId, false, zoneId);
        java.util.Map<String, Object> extra = new java.util.HashMap<>();
        extra.put("ai.matrixrobobot.context", botContext);
        threadExtraContent.set(extra);

        MatrixClient matrixClient = new MatrixClient(client, mapper, homeserver, accessToken);
        try {
            String lastReadEventId = startEventId;
            if (lastReadEventId == null) {
                RoomHistoryManager.EventInfo lastRead = historyManager.getReadReceipt(exportRoomId, sender);
                if (lastRead == null) {
                    matrixClient.sendMarkdown(responseRoomId, "No read receipt found for you in " + exportRoomId + ".");
                    return;
                }
                lastReadEventId = lastRead.eventId;
            }

            String gatherMsg = "\uD83D\uDCE8 Gathering unread messages...";
            String statusEventId = matrixClient.sendNoticeWithEventId(responseRoomId, gatherMsg);
            long gatherStart = System.currentTimeMillis();
            java.util.concurrent.atomic.AtomicBoolean gatherTimedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
            RoomHistoryManager.ProgressCallback progressCallback = (msgCount, estTokens) -> {
                if (System.currentTimeMillis() - gatherStart > GATHER_TIMEOUT_MS) {
                    gatherTimedOut.set(true);
                    if (abortFlag != null) abortFlag.set(true);
                }
            };

            RoomHistoryManager.ChatLogsResult result = historyManager.fetchUnreadMessages(exportRoomId,
                    lastReadEventId, zoneId, shouldCollectImagesForUnreadSummary(promptPrefix), true, abortFlag,
                    progressCallback);

            long gatherElapsed = System.currentTimeMillis() - gatherStart;
            if (gatherTimedOut.get() || gatherElapsed > GATHER_TIMEOUT_MS) {
                String gatheredStr = result != null && result.logs != null ? String.valueOf(result.logs.size()) : "0";
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId,
                        gatherMsg + " Aborted: gathering took over " + (GATHER_TIMEOUT_MS / 1000) + " seconds (" + gatheredStr + " messages gathered).");
                return;
            }
            if (abortFlag != null && abortFlag.get()) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId, "Gathering aborted.");
                return;
            }

            if (!hasHistoryForAIQuery(result)) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId,
                        "No unread messages found for you in " + exportRoomId + ".");
                return;
            }

            updateGatheredNotice(matrixClient, responseRoomId, exportRoomId, statusEventId, result, null,
                    formatDualTokenEstimates(String.join("\n", result.logs)));

            performAIQuery(responseRoomId, exportRoomId, result, question, promptPrefix, abortFlag, Backend.AUTO, null, AI_TIMEOUT_SECONDS, statusEventId, null);

        } catch (Exception e) {
            e.printStackTrace();
            matrixClient.sendMarkdownNotice(responseRoomId, "Error summarizing unread messages: " + e.getMessage());
        }
    }

    /**
     * Quality-filtered variant of queryAIUnread that removes messages from QUALITY_FILTER_USER.
     */
    public void queryAIUnreadFiltered(String responseRoomId, String exportRoomId, String sender, ZoneId zoneId,
            String question, String promptPrefix, java.util.concurrent.atomic.AtomicBoolean abortFlag,
            String startEventId) {
        RoomHistoryManager.EventInfo latestMsg = historyManager.getLatestMessage(exportRoomId);
        java.util.Map<String, Object> botContext = buildHistoryContext(exportRoomId, startEventId,
                latestMsg.eventId, true, zoneId);
        java.util.Map<String, Object> extra = new java.util.HashMap<>();
        extra.put("ai.matrixrobobot.context", botContext);
        threadExtraContent.set(extra);

        MatrixClient matrixClient = new MatrixClient(client, mapper, homeserver, accessToken);
        try {
            String lastReadEventId = startEventId;
            if (lastReadEventId == null) {
                RoomHistoryManager.EventInfo lastRead = historyManager.getReadReceipt(exportRoomId, sender);
                if (lastRead == null) {
                    matrixClient.sendMarkdown(responseRoomId, "No read receipt found for you in " + exportRoomId + ".");
                    return;
                }
                lastReadEventId = lastRead.eventId;
            }

            String gatherMsg = "\uD83D\uDCE8 Gathering unread messages (quality filtered)...";
            String statusEventId = matrixClient.sendNoticeWithEventId(responseRoomId, gatherMsg);
            long gatherStart = System.currentTimeMillis();
            java.util.concurrent.atomic.AtomicBoolean gatherTimedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
            RoomHistoryManager.ProgressCallback progressCallback = (msgCount, estTokens) -> {
                if (System.currentTimeMillis() - gatherStart > GATHER_TIMEOUT_MS) {
                    gatherTimedOut.set(true);
                    if (abortFlag != null) abortFlag.set(true);
                }
            };

            RoomHistoryManager.ChatLogsResult result = historyManager.fetchUnreadMessages(exportRoomId,
                    lastReadEventId, zoneId, shouldCollectImagesForUnreadSummary(promptPrefix), true, abortFlag,
                    progressCallback);

            long gatherElapsed = System.currentTimeMillis() - gatherStart;
            if (gatherTimedOut.get() || gatherElapsed > GATHER_TIMEOUT_MS) {
                String gatheredStr = result != null && result.logs != null ? String.valueOf(result.logs.size()) : "0";
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId,
                        gatherMsg + " Aborted: gathering took over " + (GATHER_TIMEOUT_MS / 1000) + " seconds (" + gatheredStr + " messages gathered).");
                return;
            }
            if (abortFlag != null && abortFlag.get()) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId, "Gathering aborted.");
                return;
            }

            // Apply quality filter
            String rangeStartEventId = firstRangeEventId(result);
            String rangeStartLabel = firstRangeLabel(result);
            result = filterHistoryUserMessages(result, QUALITY_FILTER_USER);

            if (!hasHistoryForAIQuery(result)) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId,
                        "No unread messages found for you in " + exportRoomId + " (after quality filtering).");
                return;
            }

            updateGatheredNotice(matrixClient, responseRoomId, exportRoomId, statusEventId, result.logs.size(),
                    rangeStartEventId, rangeStartLabel, null,
                    formatDualTokenEstimates(String.join("\n", result.logs)));

            performAIQuery(responseRoomId, exportRoomId, result, question, promptPrefix, abortFlag, Backend.AUTO, null, AI_TIMEOUT_SECONDS, statusEventId, null, true);

        } catch (Exception e) {
            e.printStackTrace();
            matrixClient.sendMarkdownNotice(responseRoomId, "Error summarizing unread messages: " + e.getMessage());
        }
    }

    public void queryAsk(String responseRoomId, String exportRoomId, String fromToken, String question, String promptPrefix,
                         java.util.concurrent.atomic.AtomicBoolean abortFlag, String forcedModel, int timeoutSeconds, 
                         Backend preferredBackend, ZoneId zoneId) {
        RoomHistoryManager.EventInfo latestMsg = historyManager.getLatestMessage(exportRoomId);
        java.util.Map<String, Object> botContext = buildHistoryContext(exportRoomId, fromToken,
                latestMsg.eventId, false, zoneId);
        java.util.Map<String, Object> extra = new java.util.HashMap<>();
        extra.put("ai.matrixrobobot.context", botContext);
        threadExtraContent.set(extra);

        MatrixClient matrixClient = new MatrixClient(client, mapper, homeserver, accessToken);
        try {
            // Gather to the first chained model's known input limit (chain-aware,
            // no hardcoded budget); per-attempt trim/expand adjusts from here.
            int targetPromptTokens = gatherBudgetForChain(preferredBackend, forcedModel);
            long gatherTimeoutMs = gatherTimeoutForBudget(targetPromptTokens);

            int tokenLimit = gatherTokenLimit(targetPromptTokens, question, promptPrefix);

            String gatherMsg = "\uD83D\uDCE8 Gathering messages (up to ~" + (tokenLimit >= 1000 ? String.format("%.1fk", tokenLimit / 1000.0) : tokenLimit) + " tokens)...";
            String statusEventId = matrixClient.sendNoticeWithEventId(responseRoomId, gatherMsg);
            long gatherStart = System.currentTimeMillis();
            java.util.concurrent.atomic.AtomicBoolean gatherTimedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
            RoomHistoryManager.ProgressCallback progressCallback = (msgCount, estTokens) -> {
                if (System.currentTimeMillis() - gatherStart > gatherTimeoutMs) {
                    gatherTimedOut.set(true);
                    if (abortFlag != null) abortFlag.set(true);
                }
            };

            RoomHistoryManager.ChatLogsResult history = historyManager.fetchRoomHistoryUntilLimitForModels(exportRoomId,
                    fromToken, tokenLimit, true, zoneId, true, abortFlag, progressCallback, estimateModelsForGather());

            long gatherElapsed = System.currentTimeMillis() - gatherStart;
            if (gatherTimedOut.get() || gatherElapsed > gatherTimeoutMs) {
                String gatheredStr = history != null && history.logs != null ? String.valueOf(history.logs.size()) : "0";
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId,
                        gatherMsg + " Aborted: gathering took over " + (gatherTimeoutMs / 1000) + " seconds (" + gatheredStr + " messages gathered).");
                return;
            }
            if (abortFlag != null && abortFlag.get()) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId, "Gathering aborted.");
                return;
            }

            if (!hasHistoryForAIQuery(history)) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId,
                        "No chat logs found in " + exportRoomId + ".");
                return;
            }

            updateGatheredNotice(matrixClient, responseRoomId, exportRoomId, statusEventId, history, null,
                    formatRequestTokenEstimates(question, history.logs, promptPrefix));

            performAIQuery(responseRoomId, exportRoomId, history, question, promptPrefix, abortFlag, preferredBackend, forcedModel, timeoutSeconds, statusEventId, null, false, false, fromToken, zoneId);

        } catch (Exception e) {
            e.printStackTrace();
            matrixClient.sendMarkdownNotice(responseRoomId, "Error querying AI: " + e.getMessage());
        }
    }

    /**
     * Quality-filtered variant of queryAsk that removes messages from QUALITY_FILTER_USER.
     */
    public void queryAskFiltered(String responseRoomId, String exportRoomId, String fromToken, String question, String promptPrefix,
                         java.util.concurrent.atomic.AtomicBoolean abortFlag, String forcedModel, int timeoutSeconds,
                         Backend preferredBackend, ZoneId zoneId) {
        RoomHistoryManager.EventInfo latestMsg = historyManager.getLatestMessage(exportRoomId);
        java.util.Map<String, Object> botContext = buildHistoryContext(exportRoomId, fromToken,
                latestMsg.eventId, true, zoneId);
        java.util.Map<String, Object> extra = new java.util.HashMap<>();
        extra.put("ai.matrixrobobot.context", botContext);
        threadExtraContent.set(extra);

        MatrixClient matrixClient = new MatrixClient(client, mapper, homeserver, accessToken);
        try {
            int targetPromptTokens = gatherBudgetForChain(preferredBackend, forcedModel);
            long gatherTimeoutMs = gatherTimeoutForBudget(targetPromptTokens);
            int tokenLimit = gatherTokenLimit(targetPromptTokens, question, promptPrefix);

            String gatherMsg = "\uD83D\uDCE8 Gathering messages (quality filtered, up to ~" + (tokenLimit >= 1000 ? String.format("%.1fk", tokenLimit / 1000.0) : tokenLimit) + " tokens)...";
            String statusEventId = matrixClient.sendNoticeWithEventId(responseRoomId, gatherMsg);
            long gatherStart = System.currentTimeMillis();
            java.util.concurrent.atomic.AtomicBoolean gatherTimedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
            RoomHistoryManager.ProgressCallback progressCallback = (msgCount, estTokens) -> {
                if (System.currentTimeMillis() - gatherStart > gatherTimeoutMs) {
                    gatherTimedOut.set(true);
                    if (abortFlag != null) abortFlag.set(true);
                }
            };

            RoomHistoryManager.ChatLogsResult history = historyManager.fetchRoomHistoryUntilLimitForModels(exportRoomId,
                    fromToken, tokenLimit, true, zoneId, true, abortFlag, progressCallback, estimateModelsForGather());

            long gatherElapsed = System.currentTimeMillis() - gatherStart;
            if (gatherTimedOut.get() || gatherElapsed > gatherTimeoutMs) {
                String gatheredStr = history != null && history.logs != null ? String.valueOf(history.logs.size()) : "0";
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId,
                        gatherMsg + " Aborted: gathering took over " + (gatherTimeoutMs / 1000) + " seconds (" + gatheredStr + " messages gathered).");
                return;
            }
            if (abortFlag != null && abortFlag.get()) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId, "Gathering aborted.");
                return;
            }

            // Apply quality filter
            String rangeStartEventId = firstRangeEventId(history);
            String rangeStartLabel = firstRangeLabel(history);
            history = filterHistoryUserMessages(history, QUALITY_FILTER_USER);

            if (!hasHistoryForAIQuery(history)) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId,
                        "No chat logs found in " + exportRoomId + " (after quality filtering).");
                return;
            }

            updateGatheredNotice(matrixClient, responseRoomId, exportRoomId, statusEventId, history.logs.size(),
                    rangeStartEventId, rangeStartLabel, null,
                    formatRequestTokenEstimates(question, history.logs, promptPrefix));

            performAIQuery(responseRoomId, exportRoomId, history, question, promptPrefix, abortFlag, preferredBackend, forcedModel, timeoutSeconds, statusEventId, null, true, false, fromToken, zoneId);

        } catch (Exception e) {
            e.printStackTrace();
            matrixClient.sendMarkdownNotice(responseRoomId, "Error querying AI: " + e.getMessage());
        }
    }

    private String callCerebras(String prompt, String model, boolean skipSystem, int timeoutSeconds) throws Exception {
        return callNonStreaming(getProviderConfig(Backend.CEREBRAS), prompt, model, skipSystem, false, timeoutSeconds);
    }

    private String callNonStreaming(ProviderConfig provider, String prompt, String model, boolean skipSystem,
            boolean isAsk, int timeoutSeconds) throws Exception {
        return AIRequestQueue.run(provider.displayName + " (" + model + ")",
                () -> callNonStreamingUnqueued(provider, prompt, model, skipSystem, isAsk, timeoutSeconds));
    }

    private String callNonStreamingUnqueued(ProviderConfig provider, String prompt, String model, boolean skipSystem,
            boolean isAsk, int timeoutSeconds) throws Exception {
        HttpRequest request = buildChatCompletionRequest(provider, prompt, model, skipSystem, isAsk, false, timeoutSeconds);

        System.out.println("Starting " + provider.displayName + " (" + model + ") request...");
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() == 200) {
            try {
                JsonNode root = mapper.readTree(response.body());
                JsonNode choice = root.path("choices").get(0);
                if (choice == null) {
                    throw new Exception("Missing 'choices' array");
                }
                Integer reportedInputTokens = reportedInputTokens(root);
                if (reportedInputTokens != null) {
                    TokenCalibrationManager.getInstance().recordFromUsage(
                            prompt, reportedInputTokens, root.path("model").asText(model),
                            systemPromptForRequest(skipSystem, isAsk), CHAT_FORMAT_OVERHEAD);
                }
                String text = choice.path("message").path("content").asText(null);
                if (text == null || text.trim().isEmpty()) {
                    throw new Exception("No response from " + provider.displayName + " (" + model + ").");
                }
                throwOnHardRefusal(text, provider.displayName, model);
                return text;
            } catch (Exception e) {
                if (e.getMessage() != null && e.getMessage().contains("hard refusal")) throw e;
                throw new Exception("Unexpected 200 response from " + provider.displayName + " (" + model
                        + "). Body: " + response.body(), e);
            }
        } else {
            throw new Exception(provider.displayName + " (" + model + ") failed. Status: "
                    + response.statusCode() + ", Body: " + response.body());
        }
    }

    private static Integer reportedInputTokens(JsonNode response) {
        JsonNode usage = response.path("usage");
        int tokens = usage.path("prompt_tokens").asInt(-1);
        if (tokens < 0) tokens = usage.path("input_tokens").asInt(-1);
        return tokens < 0 ? null : tokens;
    }

    private static String systemPromptForRequest(boolean skipSystem, boolean isAsk) {
        if (skipSystem) return null;
        return isAsk ? Prompts.SYSTEM_ASK : Prompts.SYSTEM_OVERVIEW;
    }

    private HttpRequest buildChatCompletionRequest(ProviderConfig provider, String prompt, String model,
            boolean skipSystem, boolean isAsk, boolean stream, int timeoutSeconds) throws Exception {
        if (provider == null || provider.apiKey == null || provider.apiKey.isEmpty()) {
            throw new Exception(provider == null ? "AI provider is not configured."
                    : provider.apiKeyName + " is not configured.");
        }

        Map<String, Object> payload = new HashMap<>();
        // For OpenRouter: send native fallback models array and request ZDR enforcement
        if (provider.backend == Backend.OPENROUTER) {
            java.util.List<String> modelsToSend = new ArrayList<>();
            try {
                java.util.Set<String> zdr = getOpenrouterZdrSet();
                for (String m : openrouterModels) {
                    if (m.contains(":free")) {
                        if (zdr != null && zdr.contains(m)) modelsToSend.add(m);
                    } else {
                        modelsToSend.add(m);
                    }
                }
            } catch (Exception e) {
                // On failure to fetch ZDR list, fall back to configured models
                modelsToSend = new ArrayList<>(openrouterModels);
            }
            if (modelsToSend.isEmpty()) modelsToSend = new ArrayList<>(openrouterModels);
            System.out.println("OpenRouter request models: " + modelsToSend);
            payload.put("models", modelsToSend);
            payload.put("messages", buildMessages(prompt, skipSystem, isAsk));
            payload.put("stream", stream);
            payload.putAll(provider.extraPayload);
        } else {
            payload.put("model", model);
            payload.put("messages", buildMessages(prompt, skipSystem, isAsk));
            payload.put("stream", stream);
            payload.putAll(provider.extraPayload);
        }
        if (provider.backend == Backend.GROQ && isGroqQwenModel(model)) {
            applyGroqQwenNonThinkingDefaults(payload);
        }
        String jsonPayload = mapper.writeValueAsString(payload);

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(provider.url))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + provider.apiKey)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .POST(HttpRequest.BodyPublishers.ofString(jsonPayload));

        if (stream) {
            builder.header("Accept", "text/event-stream");
        }
        for (Map.Entry<String, String> header : provider.extraHeaders.entrySet()) {
            builder.header(header.getKey(), header.getValue());
        }

        return builder.build();
    }


    protected String getRandomModel(List<String> models) {
        if (models == null || models.isEmpty()) {
            return "unknown-model";
        }
        return models.get(random.nextInt(models.size()));
    }

    private static final List<String> IGNORED_DOMAINS = List.of(
            "pixiv.net",
            "donmai.us");

    private static final List<String> IGNORED_USERS = List.of(
            "@bot:kitty.haus");

    protected String buildPrompt(String question, List<String> logs, String promptPrefix) {
        return buildPrompt(question, logs, promptPrefix, null);
    }

    String buildPrompt(String question, List<String> logs, String promptPrefix, String preambleAddition) {
        List<String> effectiveLogs = logs;

        // If no question is provided, filter out lines containing ignored domains
        if (question == null || question.isEmpty()) {
            effectiveLogs = new ArrayList<>();
            for (String log : logs) {
                boolean ignore = false;
                for (String domain : IGNORED_DOMAINS) {
                    if (log.toLowerCase().contains(domain.toLowerCase())) {
                        ignore = true;
                        break;
                    }
                }
                if (!ignore) {
                    for (String user : IGNORED_USERS) {
                        if (log.contains("<" + user + ">")) {
                            ignore = true;
                            break;
                        }
                    }
                }
                if (!ignore) {
                    effectiveLogs.add(log);
                }
            }
        }

        String logsStr = String.join("\n", effectiveLogs);
        String promptPreamble;
        if (question != null && !question.isEmpty()) {
            if (Prompts.DEBUGAI_PREFIX.equals(promptPrefix)) {
                promptPreamble = question + "\n\n";
            } else {
                promptPreamble = Prompts.QUESTION_PREFIX + question + Prompts.QUESTION_SUFFIX;
            }
        } else {
            promptPreamble = promptPrefix;
        }
        String addition = preambleAddition == null ? "" : preambleAddition + "\n\n";
        return promptPreamble + addition + logsStr;
    }

    private List<Map<String, String>> buildMessages(String prompt, boolean skipSystem, boolean isAsk) {
        List<Map<String, String>> messages = new ArrayList<>();
        if (!skipSystem) {
            String systemPrompt = isAsk ? Prompts.SYSTEM_ASK : Prompts.SYSTEM_OVERVIEW;
            messages.add(Map.of("role", "system", "content", systemPrompt));
        }
        messages.add(Map.of("role", "user", "content", prompt));
        return messages;
    }

    protected String trimReasoning(String r) {
        if (r == null || r.isEmpty()) return "";
        String[] lines = r.split("\n");
        List<Integer> stepIndices = new ArrayList<>();
        // Look for main list items starting at the beginning of the line
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].matches("^(\\d+\\.|\\*).*")) {
                stepIndices.add(i);
            }
        }
        
        int lastStepIdx = -1;
        if (!stepIndices.isEmpty()) {
            lastStepIdx = stepIndices.get(stepIndices.size() - 1);
        }
        
        // Strict limits: 15 lines, 2500 characters
        int maxLines = 15;
        int maxChars = 2500;
        
        StringBuilder sb = new StringBuilder();
        int lineCount = 0;
        // Build from the end (tail) upwards
        for (int i = lines.length - 1; i >= 0 && lineCount < maxLines; i--) {
            // Check character limit before appending
            if (sb.length() + lines[i].length() + 1 > maxChars) break;
            
            sb.insert(0, lines[i] + "\n");
            lineCount++;
            
            // If we've reached the start of the last identified step, stop here to avoid
            // including content from previous steps, UNLESS we must keep going to fill limits
            // (but user said "only the last line item", so stopping at lastStepIdx is correct).
            if (i == lastStepIdx) break;
        }
        
        return sb.toString().trim();
    }

    private String buildStreamingOutput(StringBuilder reasoning, StringBuilder responseContent, String footer,
            String[] clockFaces, int updateCount, long startTime) {
        StringBuilder streamingOutput = new StringBuilder();
        if (reasoning.length() > 0) {
            String r = trimReasoning(reasoning.toString());
            streamingOutput.append("> ").append(r.replace("\n", "\n> ")).append("\n\n");
        }
        if (responseContent.length() > 0) {
            streamingOutput.append(responseContent);
        }

        String output = streamingOutput.toString();
        if (output.length() > 16000) {
            output = output.substring(0, 15900) + "... [TRUNCATED]";
        }

        long elapsedMs = System.currentTimeMillis() - startTime;
        long elapsedSec = elapsedMs / 1000;
        String elapsedStr = elapsedSec < 60 ? (elapsedSec + "s") : ((elapsedSec / 60) + "m" + (elapsedSec % 60) + "s");
        String indicator = clockFaces[updateCount % clockFaces.length] + " " + elapsedStr;

        StringBuilder rendered = new StringBuilder(output);
        rendered.append("\n\n").append(indicator);
        if (footer != null && !footer.isEmpty()) {
            rendered.append("\n").append(footer);
        }
        return rendered.toString();
    }

    protected String appendMessageLink(String aiAnswer, String exportRoomId, String firstEventId, String provider, String model) {
        return appendMessageLink(aiAnswer, exportRoomId, firstEventId, provider, model, null);
    }

    protected String appendMessageLink(String aiAnswer, String exportRoomId, String firstEventId, String provider,
            String model, String shareUrl) {
        String footer = "";
        if (provider != null && !provider.isEmpty() && model != null && !model.isEmpty()) {
            String label = provider + " / " + model;
            if (shareUrl != null && !shareUrl.isBlank()) {
                footer += "\n\n_[" + label + "](" + shareUrl + ")_";
            } else {
                footer += "\n\n_" + label + "_";
            }
        } else if (shareUrl != null && !shareUrl.isBlank()) {
            footer += "\n\n" + shareUrl;
        }
        return aiAnswer + footer;
    }

    private static void updateGatheredNotice(MatrixClient matrixClient, String responseRoomId, String exportRoomId,
            String statusEventId, RoomHistoryManager.ChatLogsResult history, String targetUserDisplayName,
            String dualTokens) {
        int gatheredCount = history != null && history.logs != null ? history.logs.size() : 0;
        updateGatheredNotice(matrixClient, responseRoomId, exportRoomId, statusEventId, gatheredCount,
                firstRangeEventId(history), firstRangeLabel(history), targetUserDisplayName, dualTokens);
    }

    private static void updateGatheredNotice(MatrixClient matrixClient, String responseRoomId, String exportRoomId,
            String statusEventId, int gatheredCount, String rangeStartEventId, String rangeStartLabel,
            String targetUserDisplayName, String dualTokens) {
        String message = formatGatheredNotice(gatheredCount, exportRoomId, rangeStartEventId, rangeStartLabel,
                targetUserDisplayName, dualTokens);
        matrixClient.updateMarkdownNoticeMessage(responseRoomId, statusEventId, message);
    }

    static String firstRangeEventId(RoomHistoryManager.ChatLogsResult history) {
        if (history == null) return null;
        if (history.eventIds != null && !history.eventIds.isEmpty()
                && history.eventIds.get(0) != null && !history.eventIds.get(0).isBlank()) {
            return history.eventIds.get(0);
        }
        return (history.firstEventId != null && !history.firstEventId.isBlank()) ? history.firstEventId : null;
    }

    static String firstRangeLabel(RoomHistoryManager.ChatLogsResult history) {
        if (history == null || history.logs == null || history.logs.isEmpty()) return null;
        return extractFirstTimestamp(history.logs.get(0));
    }

    static String formatGatheredNotice(int gatheredCount, String exportRoomId,
            String rangeStartEventId, String rangeStartLabel, String targetUserDisplayName, String dualTokens) {
        String fromPart = (targetUserDisplayName != null && !targetUserDisplayName.isEmpty())
                ? " from " + targetUserDisplayName : "";
        String afterLinkPart = "";
        if (rangeStartEventId != null && !rangeStartEventId.isBlank()
                && exportRoomId != null && !exportRoomId.isBlank()) {
            String linkLabel = (rangeStartLabel != null && !rangeStartLabel.isBlank())
                    ? rangeStartLabel : "message";
            String messageLink = "https://matrix.to/#/" + exportRoomId + "/" + rangeStartEventId;
            afterLinkPart = " after [" + linkLabel + "](" + messageLink + ")";
        }
        return "\uD83D\uDCE8 Gathered " + gatheredCount + " messages" + fromPart + afterLinkPart
                + " (" + dualTokens + "). Now querying AI provider...";
    }

    static String extractFirstTimestamp(String logLine) {
        if (logLine == null || logLine.isEmpty()) return null;
        Matcher matcher = SOURCE_TIMESTAMP_PATTERN.matcher(logLine);
        if (!matcher.find()) return null;
        String date = matcher.group(1);
        String time = matcher.group(2);
        return date != null ? (date + " " + time) : time;
    }

    private static final Parser MARKDOWN_PARSER = Parser.builder()
            .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES)
            .build();
    private static final Pattern SOURCE_TIMESTAMP_PATTERN =
            Pattern.compile("^\\[(?:(\\d{4}-\\d{2}-\\d{2}) )?(\\d{1,2}:\\d{2})\\]");
    private static final Pattern ANSWER_TIMESTAMP_PATTERN = Pattern.compile(
            "\\[(?:(\\d{4}-\\d{2}-\\d{2})(?:[ T]|,\\s*))?(\\d{1,2}:\\d{2})(?:\\s*(AM|PM|am|pm)(?![\\w]))?\\](?!\\()"
                    + "|(?<![\\w/:.])(?:(\\d{4}-\\d{2}-\\d{2})(?:[ T]|,\\s*))?(\\d{1,2}:\\d{2})(?:\\s*(AM|PM|am|pm)(?![\\w]))?(?![\\w:]|\\.\\d)");
    private static final Pattern BARE_URL_PATTERN = Pattern.compile(
            "https?://[^\\s<>()\\[\\]]+(?:\\([^\\s<>()\\[\\]]*\\)[^\\s<>()\\[\\]]*)*");
    private static final Pattern STANDALONE_DATE_HEADER_PATTERN = Pattern.compile(
            "^(?:\\s*(?:#{1,6}|>|[-*+])\\s+)*[*_\\[(\\s]*(\\d{4}-\\d{2}-\\d{2})[*_\\]):\\s]*$");
    private static final Pattern HTML_ANCHOR_OPEN_PATTERN = Pattern.compile("(?is)^<a(?:\\s|>|$)");
    private static final Pattern HTML_ANCHOR_CLOSE_PATTERN = Pattern.compile("(?is)^</a\\s*>");

    private record TimestampSourceEntry(int index, String date, String time, String eventId) {}

    private record TimestampIndex(
            Map<String, List<TimestampSourceEntry>> byDateTime,
            Map<String, List<TimestampSourceEntry>> byTime) {}

    private record TextRange(int start, int end) {}

    private static final class TimestampMatch {
        final int start;
        final int end;
        final String displayText;
        final String effectiveDate;
        final String normalizedTime;
        TimestampSourceEntry resolved;

        TimestampMatch(int start, int end, String displayText, String effectiveDate, String normalizedTime) {
            this.start = start;
            this.end = end;
            this.displayText = displayText;
            this.effectiveDate = effectiveDate;
            this.normalizedTime = normalizedTime;
        }
    }

    /**
     * Links recognizable timestamp mentions in an AI answer to their matching Matrix messages
     * without touching existing Markdown links, code blocks, inline code, or URLs.
     */
    static String linkTopicTimestamps(String answer, List<String> logs, List<String> eventIds, String roomId) {
        if (answer == null || answer.isEmpty() || logs == null || eventIds == null || roomId == null || roomId.isBlank()) {
            return answer;
        }

        TimestampIndex index = indexSourceTimestamps(logs, eventIds);
        if (index.byDateTime().isEmpty()) return answer;

        int[][] lineBounds = buildLineOffsets(answer);
        int[] lineStarts = lineBounds[0];
        int[] lineEnds = lineBounds[1];
        List<TextRange> protectedRanges = collectProtectedRanges(answer, lineStarts, lineEnds);
        List<TimestampMatch> matches = collectAnswerTimestamps(answer, lineStarts, lineEnds, protectedRanges);
        if (matches.isEmpty()) return answer;

        resolveTimestamps(matches, index);
        return rewriteAnswerWithLinks(answer, matches, roomId);
    }

    private static TimestampIndex indexSourceTimestamps(List<String> logs, List<String> eventIds) {
        Map<String, List<TimestampSourceEntry>> byDateTime = new HashMap<>();
        Map<String, List<TimestampSourceEntry>> byTime = new HashMap<>();
        String currentDate = null;
        int count = Math.min(logs.size(), eventIds.size());
        for (int i = 0; i < count; i++) {
            String log = logs.get(i);
            String eventId = eventIds.get(i);
            if (log == null) continue;
            Matcher timestamp = SOURCE_TIMESTAMP_PATTERN.matcher(log);
            if (!timestamp.find()) continue;
            if (timestamp.group(1) != null) currentDate = timestamp.group(1);
            if (currentDate == null || eventId == null || eventId.isBlank()) continue;
            String normalizedTime = normalizeTime24Hour(timestamp.group(2), null);
            if (normalizedTime == null) continue;
            TimestampSourceEntry entry = new TimestampSourceEntry(i, currentDate, normalizedTime, eventId);
            byDateTime.computeIfAbsent(currentDate + " " + normalizedTime, ignored -> new ArrayList<>()).add(entry);
            byTime.computeIfAbsent(normalizedTime, ignored -> new ArrayList<>()).add(entry);
        }
        return new TimestampIndex(byDateTime, byTime);
    }

    private static int[][] buildLineOffsets(String text) {
        List<Integer> starts = new ArrayList<>();
        List<Integer> ends = new ArrayList<>();
        int n = text.length();
        int i = 0;
        while (i < n) {
            int lineStart = i;
            while (i < n && text.charAt(i) != '\n' && text.charAt(i) != '\r') {
                i++;
            }
            starts.add(lineStart);
            ends.add(i);
            if (i < n) {
                i += (text.charAt(i) == '\r' && i + 1 < n && text.charAt(i + 1) == '\n') ? 2 : 1;
            }
        }
        return new int[][] {
                starts.stream().mapToInt(Integer::intValue).toArray(),
                ends.stream().mapToInt(Integer::intValue).toArray()
        };
    }

    private static List<TextRange> collectProtectedRanges(String answer, int[] lineStarts, int[] lineEnds) {
        List<TextRange> ranges = new ArrayList<>();
        Node document = MARKDOWN_PARSER.parse(answer);
        document.accept(new AbstractVisitor() {
            int anchorStart = -1;
            int anchorDepth = 0;

            @Override public void visit(Link node) { addNodeSpans(node); }
            @Override public void visit(Image node) { addNodeSpans(node); }
            @Override public void visit(Code node) { addNodeSpans(node); }
            @Override public void visit(FencedCodeBlock node) { addNodeSpans(node); }
            @Override public void visit(IndentedCodeBlock node) { addNodeSpans(node); }
            @Override public void visit(HtmlBlock node) { addNodeSpans(node); }
            @Override public void visit(LinkReferenceDefinition node) { addNodeSpans(node); }

            @Override
            public void visit(HtmlInline node) {
                addNodeSpans(node);
                String literal = node.getLiteral();
                List<SourceSpan> spans = node.getSourceSpans();
                if (literal == null || spans.isEmpty()) return;
                int start = spanStartOffset(spans.get(0), lineStarts, lineEnds);
                int end = spanEndOffset(spans.get(spans.size() - 1), lineStarts, lineEnds);
                if (HTML_ANCHOR_OPEN_PATTERN.matcher(literal).find() && !literal.endsWith("/>")) {
                    if (anchorDepth == 0) anchorStart = start;
                    anchorDepth++;
                } else if (HTML_ANCHOR_CLOSE_PATTERN.matcher(literal).find() && anchorDepth > 0) {
                    anchorDepth--;
                    if (anchorDepth == 0 && anchorStart >= 0 && anchorStart < end) {
                        ranges.add(new TextRange(anchorStart, end));
                        anchorStart = -1;
                    }
                }
            }

            private void addNodeSpans(Node node) {
                for (SourceSpan span : node.getSourceSpans()) {
                    int start = spanStartOffset(span, lineStarts, lineEnds);
                    int end = spanEndOffset(span, lineStarts, lineEnds);
                    if (start < end) {
                        ranges.add(new TextRange(start, end));
                    }
                }
            }
        });

        Matcher urlMatcher = BARE_URL_PATTERN.matcher(answer);
        while (urlMatcher.find()) {
            ranges.add(new TextRange(urlMatcher.start(), urlMatcher.end()));
        }
        return mergeRanges(ranges);
    }

    private static int spanStartOffset(SourceSpan span, int[] lineStarts, int[] lineEnds) {
        int line = span.getLineIndex();
        if (line < 0 || line >= lineStarts.length) return 0;
        return Math.min(lineEnds[line], lineStarts[line] + Math.max(0, span.getColumnIndex()));
    }

    private static int spanEndOffset(SourceSpan span, int[] lineStarts, int[] lineEnds) {
        int line = span.getLineIndex();
        if (line < 0 || line >= lineStarts.length) return 0;
        int start = spanStartOffset(span, lineStarts, lineEnds);
        return Math.min(lineEnds[line], start + Math.max(0, span.getLength()));
    }

    private static List<TextRange> mergeRanges(List<TextRange> ranges) {
        if (ranges.size() <= 1) return ranges;
        ranges.sort(Comparator.comparingInt(TextRange::start).thenComparingInt(TextRange::end));
        List<TextRange> merged = new ArrayList<>(ranges.size());
        TextRange current = ranges.get(0);
        for (int i = 1; i < ranges.size(); i++) {
            TextRange next = ranges.get(i);
            if (next.start() <= current.end()) {
                current = new TextRange(current.start(), Math.max(current.end(), next.end()));
            } else {
                merged.add(current);
                current = next;
            }
        }
        merged.add(current);
        return merged;
    }

    private static boolean overlapsProtected(int start, int end, List<TextRange> protectedRanges) {
        for (TextRange range : protectedRanges) {
            if (range.start() >= end) break;
            if (range.end() > start) return true;
        }
        return false;
    }

    private static List<TimestampMatch> collectAnswerTimestamps(
            String answer, int[] lineStarts, int[] lineEnds, List<TextRange> protectedRanges) {
        List<TimestampMatch> matches = new ArrayList<>();
        Matcher matcher = ANSWER_TIMESTAMP_PATTERN.matcher(answer);
        matcher.useTransparentBounds(true).useAnchoringBounds(false);
        String sectionDate = null;

        for (int lineIdx = 0; lineIdx < lineStarts.length; lineIdx++) {
            int lineStart = lineStarts[lineIdx];
            int lineEnd = lineEnds[lineIdx];
            String line = answer.substring(lineStart, lineEnd);

            Matcher headerMatcher = STANDALONE_DATE_HEADER_PATTERN.matcher(line);
            if (headerMatcher.matches()) {
                int dateStart = lineStart + headerMatcher.start(1);
                int dateEnd = lineStart + headerMatcher.end(1);
                if (!overlapsProtected(dateStart, dateEnd, protectedRanges)) {
                    sectionDate = headerMatcher.group(1);
                    continue;
                }
            }

            matcher.region(lineStart, lineEnd);
            while (matcher.find()) {
                ParsedTimestampToken parsed = parseTimestampMatch(answer, matcher, protectedRanges);
                if (parsed == null) continue;
                if (parsed.explicitDateOnMatch() != null && !parsed.explicitDateOnMatch().equals(sectionDate)) {
                    sectionDate = null;
                }
                matches.add(parsed.toMatch(sectionDate));
            }
        }
        return matches;
    }

    private record ParsedTimestampToken(int start, int end, String displayText, String explicitDateOnMatch, String normalizedTime) {
        TimestampMatch toMatch(String sectionDate) {
            String effectiveDate = explicitDateOnMatch != null ? explicitDateOnMatch : sectionDate;
            return new TimestampMatch(start, end, displayText, effectiveDate, normalizedTime);
        }
    }

    private static ParsedTimestampToken parseTimestampMatch(
            String answer, Matcher matcher, List<TextRange> protectedRanges) {
        boolean bracketed = matcher.group(2) != null;
        String date = bracketed ? matcher.group(1) : matcher.group(4);
        String rawTime = bracketed ? matcher.group(2) : matcher.group(5);
        String ampm = bracketed ? matcher.group(3) : matcher.group(6);
        int start = matcher.start();
        int end = matcher.end();

        String normalizedTime = normalizeTime24Hour(rawTime, ampm);
        if (normalizedTime == null) {
            if (bracketed || ampm == null) return null;
            int timeEnd = matcher.end(5);
            if (matcher.start(6) <= timeEnd) return null;
            normalizedTime = normalizeTime24Hour(rawTime, null);
            if (normalizedTime == null) return null;
            end = timeEnd;
        }

        if (overlapsProtected(start, end, protectedRanges)) return null;
        String displayText = bracketed ? answer.substring(start + 1, end - 1) : answer.substring(start, end);
        return new ParsedTimestampToken(start, end, displayText, date, normalizedTime);
    }

    private static String normalizeTime24Hour(String rawTime, String ampm) {
        int colon = rawTime.indexOf(':');
        if (colon <= 0) return null;
        int hour;
        int minute;
        try {
            hour = Integer.parseInt(rawTime.substring(0, colon));
            minute = Integer.parseInt(rawTime.substring(colon + 1));
        } catch (NumberFormatException e) {
            return null;
        }
        if (minute < 0 || minute > 59) return null;
        if (ampm != null) {
            if (hour < 1 || hour > 12) return null;
            boolean isPm = ampm.equalsIgnoreCase("pm");
            hour = isPm ? (hour == 12 ? 12 : hour + 12) : (hour == 12 ? 0 : hour);
        } else if (hour < 0 || hour > 23) {
            return null;
        }
        return (hour < 10 ? "0" : "") + hour + ":" + (minute < 10 ? "0" : "") + minute;
    }

    private static void resolveTimestamps(List<TimestampMatch> matches, TimestampIndex index) {
        // Pass 1: explicit date (or section date) and unique time-only matches.
        for (TimestampMatch match : matches) {
            if (match.effectiveDate != null) {
                List<TimestampSourceEntry> candidates = index.byDateTime().get(match.effectiveDate + " " + match.normalizedTime);
                if (candidates != null && !candidates.isEmpty()) {
                    match.resolved = candidates.get(0);
                }
            } else {
                List<TimestampSourceEntry> candidates = index.byTime().get(match.normalizedTime);
                if (candidates != null && hasSingleDate(candidates)) {
                    match.resolved = candidates.get(0);
                }
            }
        }

        // Pass 2: disambiguate remaining time-only matches bounded by resolved neighbors.
        boolean changed;
        do {
            changed = false;
            for (int k = 0; k < matches.size(); k++) {
                TimestampMatch match = matches.get(k);
                if (match.resolved != null || match.effectiveDate != null) continue;
                TimestampSourceEntry resolved = resolveBracketedCandidate(matches, k, index);
                if (resolved != null) {
                    match.resolved = resolved;
                    changed = true;
                }
            }
        } while (changed);
    }

    private static TimestampSourceEntry resolveBracketedCandidate(
            List<TimestampMatch> matches, int pos, TimestampIndex index) {
        TimestampMatch target = matches.get(pos);
        List<TimestampSourceEntry> candidates = index.byTime().get(target.normalizedTime);
        if (candidates == null || candidates.isEmpty()) return null;

        TimestampSourceEntry left = null;
        for (int i = pos - 1; i >= 0; i--) {
            if (matches.get(i).resolved != null) {
                left = matches.get(i).resolved;
                break;
            }
        }
        TimestampSourceEntry right = null;
        for (int i = pos + 1; i < matches.size(); i++) {
            if (matches.get(i).resolved != null) {
                right = matches.get(i).resolved;
                break;
            }
        }
        if (left == null || right == null) return null;

        if (left.date().equals(right.date())) {
            int minIdx = Math.min(left.index(), right.index());
            int maxIdx = Math.max(left.index(), right.index());
            for (TimestampSourceEntry entry : candidates) {
                if (entry.date().equals(left.date()) && entry.index() >= minIdx && entry.index() <= maxIdx) {
                    return entry;
                }
            }
            return null;
        }

        if (left.index() >= right.index()
                || left.time().equals(target.normalizedTime)
                || right.time().equals(target.normalizedTime)) {
            return null;
        }

        List<TimestampSourceEntry> bounded = new ArrayList<>();
        for (TimestampSourceEntry entry : candidates) {
            if (entry.index() > left.index() && entry.index() < right.index()) {
                bounded.add(entry);
            }
        }
        return hasSingleDate(bounded) ? bounded.get(0) : null;
    }

    private static boolean hasSingleDate(List<TimestampSourceEntry> entries) {
        return !entries.isEmpty() && entries.get(0).date().equals(entries.get(entries.size() - 1).date());
    }

    private static String rewriteAnswerWithLinks(String answer, List<TimestampMatch> matches, String roomId) {
        StringBuilder out = new StringBuilder(answer.length() + 128);
        int cursor = 0;
        for (TimestampMatch match : matches) {
            if (match.resolved == null) continue;
            out.append(answer, cursor, match.start);
            out.append('[').append(match.displayText).append("](https://matrix.to/#/")
                    .append(roomId).append('/').append(match.resolved.eventId()).append(')');
            cursor = match.end;
        }
        if (cursor == 0) return answer;
        out.append(answer, cursor, answer.length());
        return out.toString();
    }

    private static List<String> filterUserMessages(List<String> logs, String userId) {
        if (logs == null || logs.isEmpty()) {
            return logs;
        }
        List<String> filtered = new ArrayList<>();
        for (String log : logs) {
            if (!log.contains("<" + userId + ">")) {
                filtered.add(log);
            }
        }
        return filtered;
    }

    static RoomHistoryManager.ChatLogsResult filterHistoryUserMessages(
            RoomHistoryManager.ChatLogsResult history, String userId) {
        return filterHistoryByUser(history, userId, false);
    }

    private static RoomHistoryManager.ChatLogsResult filterHistoryOnlyUserMessages(
            RoomHistoryManager.ChatLogsResult history, String userId) {
        return filterHistoryByUser(history, userId, true);
    }

    private static RoomHistoryManager.ChatLogsResult filterHistoryByUser(
            RoomHistoryManager.ChatLogsResult history, String userId, boolean keepMatching) {
        List<String> filteredLogs = new ArrayList<>();
        List<String> filteredEventIds = history.eventIds == null ? null : new ArrayList<>();
        java.util.Set<String> retainedEventIds = new java.util.HashSet<>();
        for (int i = 0; i < history.logs.size(); i++) {
            String log = history.logs.get(i);
            if (log.contains("<" + userId + ">") != keepMatching) continue;
            filteredLogs.add(log);
            if (filteredEventIds != null && i < history.eventIds.size()) {
                String eventId = history.eventIds.get(i);
                filteredEventIds.add(eventId);
                if (eventId != null) retainedEventIds.add(eventId);
            }
        }

        List<String> filteredPaseoLogs = null;
        List<String> filteredPaseoEventIds = null;
        java.util.Set<String> retainedPaseoEventIds = new java.util.HashSet<>();
        if (history.paseoLogs != null) {
            filteredPaseoLogs = new ArrayList<>();
            filteredPaseoEventIds = history.paseoEventIds == null ? null : new ArrayList<>();
            for (int i = 0; i < history.paseoLogs.size(); i++) {
                String log = history.paseoLogs.get(i);
                if (log.contains("<" + userId + ">") != keepMatching) continue;
                filteredPaseoLogs.add(log);
                if (filteredPaseoEventIds != null && i < history.paseoEventIds.size()) {
                    String eventId = history.paseoEventIds.get(i);
                    filteredPaseoEventIds.add(eventId);
                    if (eventId != null) retainedPaseoEventIds.add(eventId);
                }
            }
        }

        List<String> imageUrls = null;
        List<String> imageCaptions = null;
        List<String> imageEventIds = null;
        if (history.imageUrls != null) {
            imageUrls = new ArrayList<>();
            imageCaptions = new ArrayList<>();
            imageEventIds = new ArrayList<>();
            boolean hasPaseoEventIds = history.paseoLogs != null && history.paseoEventIds != null;
            java.util.Set<String> retainedImageEventIds = hasPaseoEventIds
                    ? retainedPaseoEventIds : retainedEventIds;
            if (history.imageEventIds != null && (history.eventIds != null || hasPaseoEventIds)) {
                for (int i = 0; i < history.imageUrls.size() && i < history.imageEventIds.size(); i++) {
                    String eventId = history.imageEventIds.get(i);
                    if (!retainedImageEventIds.contains(eventId)) continue;
                    imageUrls.add(history.imageUrls.get(i));
                    imageEventIds.add(eventId);
                    if (history.imageCaptions != null && i < history.imageCaptions.size()) {
                        imageCaptions.add(history.imageCaptions.get(i));
                    }
                }
            }
        }

        return new RoomHistoryManager.ChatLogsResult(filteredLogs, history.firstEventId, history.errorMessage,
                imageUrls, imageCaptions, imageEventIds, filteredEventIds,
                filteredPaseoLogs, filteredPaseoEventIds, history.antispamApplied);
    }

    public void queryUserAsk(String responseRoomId, String exportRoomId, String targetUser, String question,
                             java.util.concurrent.atomic.AtomicBoolean abortFlag, ZoneId zoneId) {
        MatrixClient matrixClient = new MatrixClient(client, mapper, homeserver, accessToken);
        try {
            int targetPromptTokens = gatherBudgetForChain(Backend.AUTO, null);
            int tokenLimit = gatherTokenLimit(targetPromptTokens, question, Prompts.ASK_PREFIX);

            String displayName = targetUser.contains(":") ? targetUser.substring(1, targetUser.indexOf(":")) : targetUser.substring(1);
            String gatherMsg = "\uD83D\uDCE8 Gathering messages from " + displayName + " (up to ~" + (tokenLimit >= 1000 ? String.format("%.1fk", tokenLimit / 1000.0) : tokenLimit) + " tokens)...";
            String statusEventId = matrixClient.sendNoticeWithEventId(responseRoomId, gatherMsg);
            long gatherStart = System.currentTimeMillis();
            java.util.concurrent.atomic.AtomicBoolean gatherTimedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
            RoomHistoryManager.ProgressCallback progressCallback = (msgCount, estTokens) -> {
                if (System.currentTimeMillis() - gatherStart > GATHER_TIMEOUT_MS) {
                    gatherTimedOut.set(true);
                    if (abortFlag != null) abortFlag.set(true);
                }
            };

            RoomHistoryManager.ChatLogsResult history = historyManager.fetchRoomHistoryUntilLimitForModels(exportRoomId,
                    null, tokenLimit, true, zoneId, true, abortFlag, progressCallback, estimateModelsForGather());

            long gatherElapsed = System.currentTimeMillis() - gatherStart;
            if (gatherTimedOut.get() || gatherElapsed > GATHER_TIMEOUT_MS) {
                String gatheredStr = history != null && history.logs != null ? String.valueOf(history.logs.size()) : "0";
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId,
                        gatherMsg + " Aborted: gathering took over " + (GATHER_TIMEOUT_MS / 1000) + " seconds (" + gatheredStr + " messages gathered).");
                return;
            }
            if (abortFlag != null && abortFlag.get()) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId, "Gathering aborted.");
                return;
            }

            if (!hasHistoryForAIQuery(history)) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId,
                        "No chat logs found in " + exportRoomId + ".");
                return;
            }

            // Filter to only messages from the target user
            String rangeStartEventId = firstRangeEventId(history);
            String rangeStartLabel = firstRangeLabel(history);
            history = filterHistoryOnlyUserMessages(history, targetUser);

            if (!hasHistoryForAIQuery(history)) {
                matrixClient.updateNoticeMessage(responseRoomId, statusEventId,
                        "No messages found from " + displayName + " in " + exportRoomId + ".");
                return;
            }

            updateGatheredNotice(matrixClient, responseRoomId, exportRoomId, statusEventId, history.logs.size(),
                    rangeStartEventId, rangeStartLabel, displayName,
                    formatRequestTokenEstimates(question, history.logs, Prompts.ASK_PREFIX));

            performAIQuery(responseRoomId, exportRoomId, history, question, Prompts.ASK_PREFIX, abortFlag, Backend.AUTO, null, AI_TIMEOUT_SECONDS, statusEventId, null, false, false, null, zoneId);

        } catch (Exception e) {
            e.printStackTrace();
            matrixClient.sendMarkdownNotice(responseRoomId, "Error querying user messages: " + e.getMessage());
        }
    }

}
