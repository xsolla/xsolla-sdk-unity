package com.xsolla.mobile.unity;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.util.Pair;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.os.HandlerCompat;

import com.xsolla.android.mobile.*;
import com.xsolla.android.mobile.Error;
import com.xsolla.android.mobile.LocaleInfo;
import com.xsolla.android.mobile.LogLevel;
import com.xsolla.android.mobile.JWT;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** @noinspection unused*/
public final class XsollaStoreClientNativeAndroid implements PurchasesUpdatedListener {
    private static final String TAG = "XsollaStoreClientNativeAndroid";

    public static final class XsollaUnityBridgeJsonCallbackUtil {
        @NonNull
        public static final String EMPTY_RESULT = "{}";
    }

    public interface IXsollaUnityBridgeJsonCallback {
        void onSuccess(@NonNull final String result);
        void onError(@NonNull final String error);
    }

    /**
     * A holder for a {@link BillingClient} that provides thread-safe
     * management methods.
     */
    private static final class AsyncBillingClientHolderSafe {
        @Nullable
        private BillingClient billingClient = null;

        /**
         * Detaches the held client and ends its connection, also while it is still connecting.
         * <p>
         * The native {@code endConnection} closes a connecting client as well, so the connection
         * it was setting up is dropped instead of completing alongside the next client's.
         */
        public void shutdown() {
            final BillingClient billingClient_;

            synchronized (this) {
                billingClient_ = billingClient;
                billingClient = null;
            }

            if (billingClient_ != null) {
                billingClient_.endConnection();
            }
        }

        public void set(@Nullable final BillingClient billingClient) {
            synchronized (this) {
                this.billingClient = billingClient;
            }
        }

        @Nullable
        public BillingClient get() {
            synchronized (this) {
                return billingClient;
            }
        }

        @NonNull
        public BillingClient getOrThrowIfNotReady() {
            final BillingClient billingClient_;
            synchronized (this) {
                billingClient_ = billingClient;
            }
            if (billingClient_ == null || !billingClient_.isReady()) {
                throw new IllegalStateException(
                    "The billing client is not available or hasn't been initialized"
                );
            }
            return billingClient_;
        }
    }

    /**
     * One consume, between the inventory reads that bracket it, as {@link ConsumeActivityTracker#start} opened it.
     */
    static final class ConsumeWindow {
        @NonNull
        final String sku;

        final boolean isOtherConsumeInFlightAtStart;

        final long skuEventsAtStart;

        final long purchaseEventsAtStart;

        final boolean isPurchaseFlowOpenAtStart;

        ConsumeWindow(
            @NonNull final String sku,
            final boolean isOtherConsumeInFlightAtStart,
            final long skuEventsAtStart,
            final long purchaseEventsAtStart,
            final boolean isPurchaseFlowOpenAtStart
        ) {
            this.sku = sku;
            this.isOtherConsumeInFlightAtStart = isOtherConsumeInFlightAtStart;
            this.skuEventsAtStart = skuEventsAtStart;
            this.purchaseEventsAtStart = purchaseEventsAtStart;
            this.isPurchaseFlowOpenAtStart = isPurchaseFlowOpenAtStart;
        }
    }

    /**
     * Tracks what changes a SKU's quantity while a consume of it runs: other consumes of the SKU and purchases.
     * <p>
     * Native consumes inventory by SKU, so the SKU's quantity read before and after a consume tells what that consume
     * did only when nothing else changed the quantity in between. Purchases are tracked for every SKU, since a
     * purchase flow does not reliably tell its SKU's units apart before it ends. A flow counts from its start until its
     * result, as its payment may complete on the server at any time in between. Changes made outside this bridge
     * (another device, the server) are not seen.
     * <p>
     * It also counts the bridge's purchases queries in flight: native answers a query sent while another one is pending
     * with that one's answer, so a read sent then may show the inventory as it was before the consume or a purchase
     * took effect.
     */
    static final class ConsumeActivityTracker {
        /**
         * Consume activity of one SKU.
         */
        private static final class SkuActivity {
            private int inFlight = 0;

            private long events = 0;
        }

        /**
         * Activity per SKU. A SKU is dropped once no consume of it is in flight, so no open window refers to a dropped
         * entry.
         */
        @NonNull
        private final Map<String, SkuActivity> bySku = new HashMap<>();

        private long purchaseEvents = 0;

        /**
         * Whether a purchase flow started and its result has not arrived yet. A flow whose result never arrives keeps
         * it set, which only leaves later unknown consume outcomes unresolved.
         */
        private boolean isPurchaseFlowOpen = false;

        private int queriesInFlight = 0;

        /**
         * Opens the window of a consume of {@code sku} that starts now.
         */
        @NonNull
        synchronized ConsumeWindow start(@NonNull final String sku) {
            final SkuActivity activity = bySku.computeIfAbsent(sku, __ -> new SkuActivity());
            final boolean isOtherConsumeInFlight = activity.inFlight > 0;

            activity.inFlight++;
            activity.events++;

            return new ConsumeWindow(sku, isOtherConsumeInFlight, activity.events, purchaseEvents, isPurchaseFlowOpen);
        }

        /**
         * Whether another consume of the window's SKU was in flight when it opened, or started or finished since.
         */
        synchronized boolean isOtherConsumeOverlapped(@NonNull final ConsumeWindow window) {
            final SkuActivity activity = bySku.get(window.sku);

            return window.isOtherConsumeInFlightAtStart || activity == null || activity.events != window.skuEventsAtStart;
        }

        /**
         * Whether a purchase flow was open when the window opened or is open now, or a purchase flow started or a
         * purchase result arrived since.
         */
        synchronized boolean isPurchaseOverlapped(@NonNull final ConsumeWindow window) {
            return window.isPurchaseFlowOpenAtStart || isPurchaseFlowOpen || purchaseEvents != window.purchaseEventsAtStart;
        }

        /**
         * Closes the window once its consume is reported.
         */
        synchronized void finish(@NonNull final ConsumeWindow window) {
            final SkuActivity activity = bySku.get(window.sku);

            if (activity != null) {
                activity.inFlight--;
                activity.events++;

                if (activity.inFlight <= 0) {
                    bySku.remove(window.sku);
                }
            }
        }

        /**
         * Records that a purchase flow started.
         */
        synchronized void onPurchaseFlowStarted() {
            purchaseEvents++;
            isPurchaseFlowOpen = true;
        }

        /**
         * Records that a purchase result or a purchase flow's error arrived.
         */
        synchronized void onPurchaseResult() {
            purchaseEvents++;
            isPurchaseFlowOpen = false;
        }

        /**
         * Records that the bridge sends a purchases query.
         *
         * @return Whether another one is in flight, so native may answer this one with that one's answer.
         */
        synchronized boolean onQueryStarted() {
            return queriesInFlight++ > 0;
        }

        /**
         * Records that a purchases query the bridge sent was answered.
         */
        synchronized void onQueryFinished() {
            queriesInFlight--;
        }
    }

    static abstract class LoginResult {
        public static final class Success extends LoginResult {
            @NonNull
            public final String accessToken;

            @Nullable
            public final String refreshToken;

            @NonNull
            public final Date accessTokenExpiryTime;

            /**
             * The OIDC ID token, present only for a sign-in granted the {@code openid} scope.
             */
            @Nullable
            public final String idToken;

            public Success(
                @NonNull final AuthToken accessToken,
                @Nullable final AuthRefreshToken refreshToken,
                @NonNull final ExpiryTime accessTokenExpiryTime
            ) {
                this(
                    accessToken.getValue().toString(),
                    refreshToken != null ? refreshToken.getValue().toString() : null,
                    accessTokenExpiryTime.toDate(),
                    null
                );
            }

            /**
             * The session a native sign-in, restore or renewal answered, expiring now when its token tells no expiry.
             */
            @NonNull
            public static Success of(@NonNull final LoginInfo loginInfo) {
                return new Success(
                    loginInfo.getToken(),
                    loginInfo.getRefreshToken().orElse(null),
                    loginInfo.getToken().getValue().getExpiryTime().orElse(ExpiryTime.now())
                );
            }

            private Success(
                @NonNull final String accessToken,
                @Nullable final String refreshToken,
                @NonNull final Date accessTokenExpiryTime,
                @Nullable final String idToken
            ) {
                this.accessToken = accessToken;
                this.refreshToken = refreshToken;
                this.accessTokenExpiryTime = accessTokenExpiryTime;
                this.idToken = idToken;
            }

            /**
             * This result with the given OIDC ID token, or none.
             */
            @NonNull
            public Success withIdToken(@Nullable final TokenValue idToken) {
                return new Success(
                    accessToken,
                    refreshToken,
                    accessTokenExpiryTime,
                    idToken != null ? idToken.toString() : null
                );
            }

            @NonNull
            public JSONObject toJson(boolean useRelativeExpirationTime) throws JSONException {
                final var json = new JSONObject();
                json.put("accessToken", accessToken);
                json.put("refreshToken",
                    !TextUtils.isEmpty(refreshToken) ? refreshToken : ""
                );
                if (useRelativeExpirationTime) {
                    json.put("expiresIn",
                        (accessTokenExpiryTime.getTime() - System.currentTimeMillis()) / 1000
                    );
                } else {
                    json.put("expirationDate", accessTokenExpiryTime.getTime() / 1000);
                }
                if (!TextUtils.isEmpty(idToken)) {
                    json.put("idToken", idToken);
                }
                return json;
            }

            @Nullable
            public static Success parseJson(
                @NonNull final JSONObject json, boolean preferRelativeExpiration
            ) {
                try {
                    final long expiresInSecs = preferRelativeExpiration
                        ? json.optLong("expiresIn", -1)
                        : -1;

                    final ExpiryTime expiryTime = expiresInSecs >= 0
                        ? ExpiryTime.ofRelativeSecs(expiresInSecs)
                        : ExpiryTime.ofEpochSecs(json.getLong("expirationDate"));

                    return new Success(
                        AuthToken.of(TokenValue.of(json.getString("accessToken")).getRightOrThrow()),
                        AuthRefreshToken.of(TokenValue.of(json.getString("refreshToken")).getRightOrThrow()),
                        expiryTime
                    );
                } catch (Exception e) {
                    logError("Failed to parse LoginResult.Success JSON object: " + e);
                    return null;
                }
            }

            @Nullable
            public static Success parseJson(
                @Nullable final String jsonStr, boolean preferRelativeExpiration
            ) {
                final var maybeJsonStr = Optional.ofNullable(jsonStr).filter(s -> !TextUtils.isEmpty(s));
                final var maybeJson = maybeJsonStr.flatMap(JsonHelper::parse);
                return maybeJson.map(json -> parseJson(json, preferRelativeExpiration)).orElse(null);
            }
        }

        public static final class Failure extends LoginResult {
            @NonNull
            public final String msg;

            public Failure(@NonNull final String msg) {
                this.msg = msg;
            }
        }

        public void voidFold(
            @NonNull final Consumer<Success> onSuccess,
            @NonNull final Consumer<Failure> onFailure
        ) {
            if (this instanceof Success) {
                onSuccess.accept((Success) this);
            } else {
                assert this instanceof Failure;
                onFailure.accept((Failure) this);
            }
        }
    }

    /**
     * Which kind of session the user last signed in with, per login project and OAuth 2.0 client, kept across launches.
     * <p>
     * The native SDK saves one session per kind of sign-in, but has no query for the kind the user last chose, so the
     * bridge records it after each native sign-in success and routes restores, renewals and sign-outs by it. A password
     * session must never reach the widget calls: their renewal saves it as a widget session, and their failure opens the
     * widget UI. No record means a widget session, which every install signed in with before password sign-in existed.
     * <p>
     * {@link #clear} starts a new generation, and {@link #record} records nothing for a sign-in that began in an earlier
     * one: the sign-out that ran meanwhile discarded what that sign-in saved.
     */
    static final class LoginSessionKinds {
        /** The bridge's own preferences file, apart from the native SDK's. */
        @NonNull
        static final String PREFERENCES_NAME = "com.xsolla.mobile.unity.login_sessions";

        enum Kind {
            WIDGET("widget"),
            PASSWORD("password");

            /** The value stored for the kind. */
            @NonNull
            final String value;

            Kind(@NonNull final String value) {
                this.value = value;
            }
        }

        @NonNull
        private final SharedPreferences preferences;

        /** The number of {@link #clear} calls so far. */
        private long generation = 0;

        LoginSessionKinds(@NonNull final SharedPreferences preferences) {
            this.preferences = preferences;
        }

        /**
         * The generation a sign-in starting now belongs to, for {@link #record}.
         */
        synchronized long getGeneration() {
            return generation;
        }

        /**
         * Whether the user last signed in to the client of {@code args} with a password.
         */
        synchronized boolean isPassword(@NonNull final LoginXsollaPassword.Args args) {
            return Kind.PASSWORD.value.equals(preferences.getString(key(args), null));
        }

        /**
         * Records {@code kind} as the last sign-in unless {@link #clear} ran after the sign-in began in {@code generation},
         * and answers whether it did.
         */
        synchronized boolean record(
            @NonNull final LoginXsollaPassword.Args args, @NonNull final Kind kind, final long generation
        ) {
            if (generation != this.generation) {
                return false;
            } else {
                preferences.edit().putString(key(args), kind.value).apply();
                return true;
            }
        }

        /**
         * Drops the record of the client of {@code args}, for a saved session the native SDK found gone; sign-ins already
         * running still record.
         */
        synchronized void forget(@NonNull final LoginXsollaPassword.Args args) {
            preferences.edit().remove(key(args)).apply();
        }

        /**
         * Drops the record of the client of {@code args}, where the configuration names one, and starts a new
         * generation, so no sign-in already running records.
         */
        synchronized void clear(@Nullable final LoginXsollaPassword.Args args) {
            generation++;
            if (args != null) {
                preferences.edit().remove(key(args)).apply();
            }
        }

        /**
         * The preference key of the client of {@code args}: its login project and its OAuth 2.0 client ID.
         */
        @NonNull
        static String key(@NonNull final LoginXsollaPassword.Args args) {
            return "kind." + args.getLoginUuid() + "." + args.getOAuth2ClientId().toInteger();
        }
    }

    @NonNull
    private final Activity activity;

    @NonNull
    private final AsyncBillingClientHolderSafe billingClientHolder = new AsyncBillingClientHolderSafe();

    @NonNull
    private final Handler mainThreadHandler = HandlerCompat.createAsync(Looper.getMainLooper());

    private volatile IXsollaUnityBridgeJsonCallback m_stateCallback;
    private volatile IXsollaUnityBridgeJsonCallback m_purchaseCallback;

    @NonNull
    private static final AtomicReference<JWTRefresher> jwtRefresher = new AtomicReference<>(null);

    /**
     * The JWT last handed to this store's native SDK in JWT mode, or null outside JWT mode: the configured one from
     * {@code Initialize}, then each one {@code UpdateAccessToken} sends to the store's own refresher, set before the
     * refresher gets it.
     * <p>
     * The native SDK takes JWTs only from this bridge, so this is the token it authenticates with from its next
     * authentication on. {@code GetAccessToken} answers with the one current when it was called: the native SDK adopts
     * a queued JWT on the pool thread that answers the read, so a read followed at once by an update could otherwise
     * answer the new token.
     */
    @NonNull
    private final AtomicReference<HandedJwt> handedJwt = new AtomicReference<>(null);

    /**
     * A JWT handed to the native SDK, with the {@link JWTRefresher} wired to the authenticator that takes it.
     */
    private static final class HandedJwt {
        @NonNull
        final JWTRefresher refresher;

        @NonNull
        final JWT jwt;

        HandedJwt(
            @NonNull final JWTRefresher refresher,
            @NonNull final JWT jwt
        ) {
            this.refresher = refresher;
            this.jwt = jwt;
        }
    }

    enum SimpleMode {
        Off,
        ServerTokens,
        WebShop
    }

    private static boolean logsDebugEnabled = false;
    private static boolean logsWarningEnabled = false;
    private static boolean logsErrorEnabled = false;

    /**
     * Whether logged secrets are obfuscated, from the {@code secretsObfuscated} setting of the last configuration
     * {@code Initialize} applied, like the log level.
     * <p>
     * Off by default, as the native SDK's {@code LogSettings.withSecretsObfuscated}; when on, in every build.
     */
    private static volatile boolean secretsObfuscated = false;

    /**
     * The string value of a JSON key that names a token, a secret or a receipt: {@code accessToken},
     * {@code refresh_token}, {@code token}, {@code paymentToken}, {@code access_token_secret}, {@code receipt} and the
     * like.
     */
    private static final Pattern SECRET_JSON_VALUE =
        Pattern.compile("(\"[A-Za-z_]*(?:[Tt]oken|[Ss]ecret|[Rr]eceipt)\"\\s*:\\s*\")((?:[^\"\\\\]|\\\\.)*)(?=\")");
    private static boolean useRestore = true;

    /**
     * Whether consumes go to the user's inventory, i.e. the project does not use the Event API.
     * <p>
     * Only an inventory consume can end with an unknown outcome, so only it reads the SKU's quantity around the
     * consume (see {@link #consumeWithOutcomeCheck}).
     */
    private static boolean inventoryConsume = true;

    /**
     * How long a consume whose outcome is unknown waits before it reads the inventory again, so that a request the
     * server is still processing has landed by then.
     */
    private static final long CONSUME_OUTCOME_CHECK_DELAY_MILLIS = 3000;

    @NonNull
    private static SimpleMode simpleMode = SimpleMode.Off;

    private static boolean useBuyButtonSolution = false;

    private static boolean emailCollectionConsentOptIn = false;

    private static boolean queryCancellationReasonEnabled = false;

    private static boolean redirectAppRelaunchEnabled = false;

    private static boolean collapseRestoredMultiUnitPurchases = false;

    @Nullable
    private static String webshopUrl = null;

    @Nullable
    private static String userId = null;

    @Nullable
    private static String redirectUrl = null;

    private static boolean fetchPersonalizedProductsOnly = true;

    @Nullable
    private static ConfigWithoutIntegration.Payments.DomainOverrideConfig domainOverrideConfig = null;

    @Nullable
    private static String trackingId = null;

    private static boolean fetchProductsWithGeoLocale = false;

    // Pre-existing per-query flag (per-sku-fetch-public-api.md §4), not one of the new §3 knobs:
    // when true a fetch tolerates SKUs the backend reports as non-existent (skip + warn), failing
    // only when all requested SKUs are missing. Read top-level from the C# config (wire key
    // `skipNonExistentProductsOnQuery`), like the two product flags above. Default true matches
    // the native default.
    private static boolean skipNonExistentProductsOnQuery = true;

    /**
     * Cancellers of the purchases that may still be open, all of which {@code CancelActivePurchase} cancels, as the Unity
     * side may run several purchases at once.
     * <p>
     * A purchase removes its canceller when it ends before its billing flow runs. A flow that runs reports through
     * {@link #onPurchasesUpdated} without naming its canceller, so that canceller stays until the next cancel, which only
     * flags the finished flow.
     */
    @NonNull
    private final Set<BillingFlowCanceller> purchaseCancellers = ConcurrentHashMap.newKeySet();

    @NonNull
    private final ConsumeActivityTracker consumeActivity = new ConsumeActivityTracker();

    @NonNull
    private final LoginSessionKinds loginSessionKinds;

    /** @noinspection unused*/
    public XsollaStoreClientNativeAndroid(@NonNull final Activity activity) {
        this.activity = activity;
        this.loginSessionKinds = new LoginSessionKinds(
            activity.getApplicationContext().getSharedPreferences(LoginSessionKinds.PREFERENCES_NAME, Context.MODE_PRIVATE)
        );
    }

    static void logDebug(String msg) {
        if (logsDebugEnabled)
            Log.d(TAG, msg);
    }

    /**
     * The secret as a log may hold it: obfuscated while {@link #secretsObfuscated} is on, whole otherwise.
     * <p>
     * The obfuscation is the native SDK's {@code StringUtils.obfuscate}, ported because that class is package-private
     * and keyed to the native library's own build type, so one token reads the same in both logs. A value too short
     * to spare its last 12 characters is replaced by a hash of it, which still tells two values apart.
     */
    @NonNull
    private static String mask(@Nullable final String secret) {
        if (!secretsObfuscated) {
            return String.valueOf(secret);
        } else if (secret == null || secret.isEmpty()) {
            return "<absent>";
        } else if (secret.length() < 16) {
            return String.format(Locale.ROOT, "#%08x", (int) stableHash64(secret));
        } else {
            return "..." + secret.substring(secret.length() - 12);
        }
    }

    /**
     * The JSON with the value of each key naming a token, a secret or a receipt passed through {@link #mask}.
     */
    @Nullable
    static String maskJson(@Nullable final String json) {
        if (!secretsObfuscated || json == null) {
            return json;
        } else {
            final Matcher matcher = SECRET_JSON_VALUE.matcher(json);
            final StringBuffer masked = new StringBuffer();
            while (matcher.find()) {
                matcher.appendReplacement(masked, Matcher.quoteReplacement(matcher.group(1) + mask(matcher.group(2))));
            }
            return matcher.appendTail(masked).toString();
        }
    }

    /**
     * The native SDK's {@code HashUtils.computeStableHash64}: FNV-1a over the UTF-8 bytes, finalized with the
     * MurmurHash3 64-bit mixer.
     */
    private static long stableHash64(@NonNull final String value) {
        long hash = 0xCBF29CE484222325L;
        for (final byte b : value.getBytes(StandardCharsets.UTF_8)) {
            hash = (hash ^ (b & 0xFF)) * 0x100000001B3L;
        }
        hash ^= hash >>> 33;
        hash *= 0xFF51AFD7ED558CCDL;
        hash ^= hash >>> 33;
        hash *= 0xC4CEB9FE1A85EC53L;
        hash ^= hash >>> 33;
        return hash;
    }

    private static void logWarning(String msg) {
        if (logsWarningEnabled)
            Log.w(TAG, msg);
    }

    private static void logError(String msg) {
        if (logsErrorEnabled)
            Log.e(TAG, msg);
    }

    /**
     * Makes a failure the bridge raises for a purchase name its SKU, as the native SDK does for every failure of a product
     * billing flow, so the Unity side can tell which of several waiting purchases it answers.
     * <p>
     * Appends {@code " (sku=<id>)"} unless the message already names that SKU. A longer SKU that starts with it, such as
     * {@code sku=gold_big} for {@code gold}, does not count: the Unity side reads a named SKU up to the first character an
     * SKU can't contain.
     */
    @NonNull
    private static BillingResult withSkuContext(@NonNull final BillingResult result, @NonNull final String sku) {
        final String skuContext = "sku=" + sku;
        final Pattern namesSku = Pattern.compile(Pattern.quote(skuContext) + "(?![A-Za-z0-9_.\\-])");
        if (sku.isEmpty() || namesSku.matcher(result.getDebugMessage()).find()) {
            return result;
        }
        return BillingResult.newBuilder()
            .setResponseCode(result.getResponseCode())
            .setDebugMessage(result.getDebugMessage() + " (" + skuContext + ")")
            .build();
    }

    private void reportPurchaseError(
        @NonNull final BillingResult billingResult,
        @NonNull final String sku,
        @NonNull final JsonHelper.PurchaseFailureReason reason
    ) {
        final BillingResult skuBillingResult = withSkuContext(billingResult, sku);

        logError(skuBillingResult.toString());

        consumeActivity.onPurchaseResult();

        mainThreadHandler.post(() -> {
            final IXsollaUnityBridgeJsonCallback purchaseCallback = m_purchaseCallback;
            if (purchaseCallback != null) {
                purchaseCallback.onError(JsonHelper.billingResultToJson(skuBillingResult, reason));
            }
        });
    }

    public void Initialize(
        @NonNull final String argsJson,
        @Nullable final String additionalSettingsJson,
        @NonNull final IXsollaUnityBridgeJsonCallback stateCallback,
        @NonNull final IXsollaUnityBridgeJsonCallback purchaseCallback,
        @Nullable final IXsollaUnityBridgeJsonCallback paymentEventCallback
    ) {
        m_stateCallback = stateCallback;
        m_purchaseCallback = purchaseCallback;

        final var maybeJson = JsonHelper.parse(argsJson);
        final var maybeSettingsJson = maybeJson.flatMap(json -> JsonHelper.getChildObject(json, "settings"));
        final var debug = maybeJson.map(JsonHelper::jsonToDebug);
        final var logs = maybeJson.map(JsonHelper::jsonToLog);

        final Optional<JSONObject> maybeAdditionalSettingsJson = Optional.ofNullable(additionalSettingsJson)
            .filter(__ -> !__.isBlank())
            .flatMap(JsonHelper::parse);

        final Optional<RetryPolicies> maybeRetryPolicies =
            maybeAdditionalSettingsJson.flatMap(additionalSettingsJson_ ->
                JsonHelper.getChildObject(additionalSettingsJson_, "retryPolicies")
                    .flatMap(retryPoliciesJson ->
                        Optional.ofNullable(JsonHelper.parseRetryPolicies(retryPoliciesJson))
                    )
            );

        //XsollaLogLevel{ Debug,  Warning,  Error,  None }
        logsDebugEnabled = logs.map( l -> l.equals("Debug")).orElse(false);
        logsWarningEnabled = logs.map( l -> l.equals("Debug") || l.equals("Warning")).orElse(false);
        logsErrorEnabled = logs.map( l -> !l.equals("None")).orElse(false);
        secretsObfuscated = maybeJson.map(json -> json.optBoolean("secretsObfuscated", false)).orElse(false);

        useRestore = maybeSettingsJson
            .map(settingsJson -> settingsJson.optBoolean("localPurchasesRestore"))
            .orElse(true);

        inventoryConsume = maybeSettingsJson
            .map(settingsJson -> !settingsJson.optString("webhooksMode", "").equalsIgnoreCase("eventsapi"))
            .orElse(true);

        simpleMode = maybeJson
            .map(json -> json.optString("simpleMode", ""))
            .filter(str -> !TextUtils.isEmpty(str))
            .flatMap(str -> {
                logDebug("Parsing `SimpleMode` setting value: " + str);

                try {
                    return Optional.of(SimpleMode.valueOf(str));
                } catch (IllegalArgumentException e) {
                    logDebug("Failed to parse `SimpleMode` value: " + e);
                    return Optional.empty();
                }
            })
            .orElse(SimpleMode.Off);

        useBuyButtonSolution = maybeSettingsJson
            .map(settingsJson -> settingsJson.optBoolean("useBuyButtonSolution"))
            .orElse(false);

        emailCollectionConsentOptIn = maybeSettingsJson
            .map(settingsJson -> settingsJson.optBoolean("emailCollectionConsentOptInEnabled"))
            .orElse(false);

        webshopUrl = maybeSettingsJson
            .map(settingsJson -> settingsJson.optString("webShopUrl"))
            .filter(str -> !TextUtils.isEmpty(str))
            .orElse(null);

        userId = maybeJson
            .map(json -> json.optString("userId"))
            .filter(str -> !TextUtils.isEmpty(str))
            .orElse(null);

        redirectUrl = maybeSettingsJson
            .flatMap(settingsJson -> JsonHelper
                .getChildObject(settingsJson, "redirectSettings")
                .map(redirectSettingsJson -> redirectSettingsJson.optString("redirectUrl"))
            )
            .filter(str -> !TextUtils.isEmpty(str))
            .orElse(null);

        fetchPersonalizedProductsOnly = maybeJson
            .map(json -> json.optBoolean("fetchPersonalizedProductsOnly", true))
            .orElse(true);

        domainOverrideConfig = maybeJson
            .map(json -> {
                String prodUrl = json.optString("customPayStationDomainProduction", "");
                if (prodUrl.isBlank()) {
                    prodUrl = null;
                }

                String sandboxUrl = json.optString("customPayStationDomainSandbox", "");
                if (sandboxUrl.isBlank()) {
                    sandboxUrl = null;
                }

                if (prodUrl == null && sandboxUrl == null) return null;

                return ConfigWithoutIntegration.Payments.DomainOverrideConfig.getDefault()
                    .withProductionDomain(prodUrl)
                    .withSandboxDomain(sandboxUrl);
            })
            .filter(Objects::nonNull)
            .orElse(null);

        trackingId = maybeJson
            .map(json -> json.optString("trackingId"))
            .filter(s -> !TextUtils.isEmpty(s.trim()))
            .orElse(null);

        fetchProductsWithGeoLocale = maybeJson
            .map(json -> json.optBoolean("fetchProductsWithGeoLocale", false))
            .orElse(false);

        skipNonExistentProductsOnQuery = maybeJson
            .map(json -> json.optBoolean("skipNonExistentProductsOnQuery", true))
            .orElse(true);

        final Optional<JSONObject> maybeAdvancedSettings =
            maybeSettingsJson.flatMap(settingsJson ->
                JsonHelper.getChildObject(settingsJson, "advancedSettingsAndroid")
            );

        final Optional<Set<String>> maybeUserBlacklistedProviders =
            maybeAdvancedSettings.flatMap(advancedSettings ->
                JsonHelper.getStringSet(advancedSettings, "userBlacklistedProviders")
            );

        final Optional<Boolean> maybeInternalProviderBlacklistEnabled =
            maybeAdvancedSettings.flatMap(advancedSettings ->
                JsonHelper.jsonToBoolean(advancedSettings, "internalProviderBlacklistEnabled")
            );

        final Optional<Set<String>> maybeUserBlacklistedTWAProviders =
            maybeAdvancedSettings.flatMap(advancedSettings ->
                JsonHelper.getStringSet(advancedSettings, "userBlacklistedTWAProviders")
            );

        final Optional<Boolean> maybeInternalTWAProviderBlacklistEnabled =
            maybeAdvancedSettings.flatMap(advancedSettings ->
                JsonHelper.jsonToBoolean(advancedSettings, "internalTWAProviderBlacklistEnabled")
            );

        final Optional<Map<String, Float>> maybeProviderPriorityWeights =
            maybeAdvancedSettings.flatMap(advancedSettings ->
                Optional.ofNullable(advancedSettings.optJSONObject("userProviderPriorityWeights"))
                    .flatMap(weightsJson -> {
                        final Map<String, Float> weights = new HashMap<>(weightsJson.length());

                        weightsJson.keys().forEachRemaining(key -> {
                            Float value;

                            try {
                                value = (float) weightsJson.getDouble(key);
                            } catch (Exception e) {
                                value = null;
                            }

                            if (value != null) {
                                weights.put(key, value);
                            }
                        });

                        return weights.isEmpty() ? Optional.empty() : Optional.of(weights);
                    })
            );

        final Optional<Boolean> maybeFallbackToFirstAvailableTWAProvider =
            maybeAdvancedSettings.flatMap(advancedSettings ->
                JsonHelper.jsonToBoolean(advancedSettings, "fallbackToFirstAvailableTWAProvider")
            );

        queryCancellationReasonEnabled = maybeAdvancedSettings
            .map(advancedSettings -> advancedSettings.optBoolean("queryCancellationReasonEnabled"))
            .orElse(false);

        redirectAppRelaunchEnabled = maybeAdvancedSettings
            .map(advancedSettings -> advancedSettings.optBoolean("redirectAppRelaunchEnabled"))
            .orElse(false);

        // Canonical flag lives on XsollaClientSettings (settings.collapseRestoredMultiUnitPurchases),
        // shared with the standalone implementation. The AdvancedSettingsAndroid key is kept as a
        // backward-compatible fallback; either one enabling collapse is honored.
        collapseRestoredMultiUnitPurchases = maybeSettingsJson
            .map(settingsJson -> settingsJson.optBoolean("collapseRestoredMultiUnitPurchases"))
            .orElse(false) || maybeAdvancedSettings
                .map(advancedSettings -> advancedSettings.optBoolean("collapseRestoredMultiUnitPurchases"))
                .orElse(false);

        logDebug("Initialize: " + maskJson(argsJson));
        logDebug("SimpleMode: " + simpleMode);
        logDebug("UseBuyButtonSolution: " + useBuyButtonSolution);
        logDebug("LocalPurchasesRestore: " + useRestore);
        logDebug("WebShopUrl: " + (webshopUrl != null ? webshopUrl : "N/A"));
        logDebug("UserId: " + (userId != null ? userId : "N/A"));
        logDebug("RedirectUrl: " + (redirectUrl != null ? redirectUrl : "N/A"));
        logDebug("FetchPersonalizedProductsOnly: " + fetchPersonalizedProductsOnly);
        logDebug("TrackingId: " + (trackingId != null ? trackingId : "N/A"));
        logDebug("FetchProductsWithGeoLocale: " + fetchProductsWithGeoLocale);
        logDebug("SkipNonExistentProductsOnQuery: " + skipNonExistentProductsOnQuery);
        logDebug("QueryCancellationReasonEnabled: " + queryCancellationReasonEnabled);
        logDebug("RedirectAppRelaunchEnabled: " + redirectAppRelaunchEnabled);
        logDebug("CollapseRestoredMultiUnitPurchases: " + collapseRestoredMultiUnitPurchases);
//      logDebug("InvokePurchasesUpdatedIfOrderIdMissing: " + fetchProductsWithGeoLocale);
        logDebug("AdditionalSettings: " + maskJson(String.valueOf(maybeAdditionalSettingsJson.orElse(null))));

        // Per-SKU product-fetch tunables. Unity governs them for every platform and resolves nulls to
        // its own defaults before sending concrete values in the additional settings, so the bridge
        // applies exactly what it receives and owns no defaults. When the object is absent (no extensions
        // configured) native's own builder defaults apply.
        final Optional<JSONObject> maybeProductFetchSettings =
            maybeAdditionalSettingsJson.flatMap(json -> JsonHelper.getChildObject(json, "productFetchSettings"));

        maybeProductFetchSettings.ifPresent(settings ->
            logDebug("ProductFetch: maxItemsPerRequest=" + settings.optInt("maxItemsPerRequest")
                + " maxParallelRequests=" + settings.optInt("maxParallelRequests")
                + " cacheTtlMillis=" + settings.optLong("cacheTtlMillis"))
        );

        // If there's an existing instance for some reason,
        // shut it down gracefully.
        billingClientHolder.shutdown();

        final var config = maybeJson.flatMap(JsonHelper::jsonToConfig);

        handedJwt.set(config
            .map(Config::getIntegration)
            .filter(Config.Integration.Xsolla.class::isInstance)
            .map(integration -> ((Config.Integration.Xsolla) integration).getAuthentication())
            .filter(Config.Integration.Xsolla.Authentication.ForJWT.class::isInstance)
            .map(authentication -> (Config.Integration.Xsolla.Authentication.ForJWT) authentication)
            .filter(forJwt -> forJwt.getRefresher() != null)
            .map(forJwt -> new HandedJwt(forJwt.getRefresher(), forJwt.getJwt()))
            .orElse(null)
        );

        final var billingClient = BillingClient
            .newBuilder(activity)
            .setConfig(config
                .map(config_ -> config_
                    .withCommon(common -> {
                        var updatedCommon = common
                            .withDebugEnabled(debug.orElse(false))
                            .withRetryPolicies(maybeRetryPolicies.orElse(null))
                            .withCollapseRestoredMultiUnitPurchases(collapseRestoredMultiUnitPurchases);

                        if (maybeProductFetchSettings.isPresent()) {
                            final JSONObject fetch = maybeProductFetchSettings.get();
                            updatedCommon = updatedCommon
                                .withMaxItemsPerProductRequest(fetch.optInt("maxItemsPerRequest"))
                                .withMaxParallelProductRequests(fetch.optInt("maxParallelRequests"))
                                .withProductCacheTtlMillis(fetch.optLong("cacheTtlMillis"));
                        }

                        return updatedCommon;
                    })
                    .withPayments(payments -> {
                        ConfigWithoutIntegration.Payments.Activity newActivity = payments.getActivity();
                        if (newActivity == null) {
                            newActivity = ActivityUtils.getDefaultActivity();
                        }

                        if (maybeUserBlacklistedProviders.isPresent() ||
                            maybeInternalProviderBlacklistEnabled.isPresent() ||
                            maybeUserBlacklistedTWAProviders.isPresent() ||
                            maybeInternalTWAProviderBlacklistEnabled.isPresent() ||
                            maybeProviderPriorityWeights.isPresent() ||
                            maybeFallbackToFirstAvailableTWAProvider.isPresent()) {
                            if (newActivity.isCustomTabs()) {
                                final ConfigWithoutIntegration.Payments.Activity.CustomTabs customTabs =
                                    (ConfigWithoutIntegration.Payments.Activity.CustomTabs) newActivity;

                                newActivity = customTabs
                                    .withBlacklistedProviders(maybeUserBlacklistedProviders.orElse(null))
                                    .withInternalProviderBlacklistEnabled(
                                        maybeInternalProviderBlacklistEnabled.orElse(
                                            customTabs.isInternalProviderBlacklistEnabled()
                                        )
                                    )
                                    .withBlacklistedTWAProviders(maybeUserBlacklistedTWAProviders.orElse(null))
                                    .withInternalTWAProviderBlacklistEnabled(
                                        maybeInternalTWAProviderBlacklistEnabled.orElse(
                                            customTabs.isInternalTWAProviderBlacklistEnabled()
                                        )
                                    )
                                    .withProviderWeights(maybeProviderPriorityWeights.orElse(null))
                                    .withFallbackToFirstAvailableTWAProvider(
                                        maybeFallbackToFirstAvailableTWAProvider.orElse(
                                            customTabs.isFallbackToFirstAvailableTWAProvider()
                                        )
                                    );
                            } else if (newActivity.isTrustedWebActivity()) {
                                final ConfigWithoutIntegration.Payments.Activity.TrustedWebActivity trustedWebActivity =
                                    (ConfigWithoutIntegration.Payments.Activity.TrustedWebActivity) newActivity;

                                newActivity = trustedWebActivity
                                    .withBlacklistedProviders(maybeUserBlacklistedProviders.orElse(null))
                                    .withInternalProviderBlacklistEnabled(
                                        maybeInternalProviderBlacklistEnabled.orElse(
                                            trustedWebActivity.isInternalProviderBlacklistEnabled()
                                        )
                                    )
                                    .withBlacklistedTWAProviders(maybeUserBlacklistedTWAProviders.orElse(null))
                                    .withInternalTWAProviderBlacklistEnabled(
                                        maybeInternalTWAProviderBlacklistEnabled.orElse(
                                            trustedWebActivity.isInternalTWAProviderBlacklistEnabled()
                                        )
                                    )
                                    .withProviderWeights(maybeProviderPriorityWeights.orElse(null))
                                    .withFallbackToFirstAvailableTWAProvider(
                                        maybeFallbackToFirstAvailableTWAProvider.orElse(
                                            trustedWebActivity.isFallbackToFirstAvailableTWAProvider()
                                        )
                                    );
                            } else {
                                logWarning("Browser provider configuration has been specified, but the activity type " +
                                    "isn't either `WebViewType.System` or `WebViewType.Trusted` (current=" +
                                    newActivity.getClass().getSimpleName() + ")"
                                );
                            }
                        }

                        ConfigWithoutIntegration.Payments.EventListeners eventListeners = null;
                        if (paymentEventCallback != null) {
                            final Consumer<JsonHelper.PaymentEventType> dispatchEvent = paymentEventType -> {
                                final String jsonStr = JsonHelper.paymentEventToJson(paymentEventType);
                                if (jsonStr == null) {
                                    logError("Failed to convert payment event to JSON string: " + paymentEventType);
                                    return;
                                }

                                paymentEventCallback.onSuccess(jsonStr);
                            };

                            eventListeners = ConfigWithoutIntegration.Payments.EventListeners.getDefault()
                                .withOpenedListener(() -> {
                                    dispatchEvent.accept(JsonHelper.PaymentEventType.Opened);
                                })
                                .withLoadedListener(() -> {
                                    dispatchEvent.accept(JsonHelper.PaymentEventType.Loaded);
                                })
                                .withCompletedListener(() -> {
                                    dispatchEvent.accept(JsonHelper.PaymentEventType.Completed);
                                })
                                .withCancelledListener(() -> {
                                    dispatchEvent.accept(JsonHelper.PaymentEventType.Cancelled);
                                });
                        }

                        return payments
                            .withActivity(newActivity)
                            .withBuyButtonSolutionEnabled(useBuyButtonSolution)
                            .withEmailCollectionConsentOptInEnabled(emailCollectionConsentOptIn)
                            .withQueryCancellationReasonEnabled(queryCancellationReasonEnabled)
                            .withRedirectAppRelaunch(redirectAppRelaunchEnabled)
                            .withEventListeners(eventListeners)
                            .withDomainOverrideConfig(domainOverrideConfig);
                    })
                )
                .orElse(null)
            )
            .setListener(this)
            .build();

        billingClientHolder.set(billingClient);

        billingClient.startConnection(new BillingClientStateListener() {
            @Override
            public void onBillingServiceDisconnected() {
                // Only this session answers: `Deinitialize` may have cleared the callback, or a later
                // `Initialize` replaced it, before the native SDK reports back.
                if (m_stateCallback == stateCallback) {
                    stateCallback.onError("Billing client has disconnected from the services.");
                }
            }

            @Override
            public void onBillingSetupFinished(@NonNull final BillingResult result) {
                if (m_stateCallback != stateCallback) {
                    return;
                }
                if (result.getResponseCode() != BillingClient.BillingResponseCode.OK) {
                    stateCallback.onError(result.toString());
                } else {
                    stateCallback.onSuccess("");
                }
            }
        });
    }

    public void Restore(
        @NonNull final String argsJson,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        logDebug("Restore: " + maskJson(argsJson));

        if (!useRestore) { // ignore restore

            callback.onSuccess("{\"purchases\": []}");
            return;
        }

        final var billingClient = billingClientHolder.getOrThrowIfNotReady();
        final var json = JsonHelper.parse(argsJson);
        final var productType = json.map(JsonHelper::jsonToProductType);

        final var params = QueryPurchasesParams
            .newBuilder()
            .setProductType(productType.orElse(BillingClient.ProductType.INAPP))
            .build();

        consumeActivity.onQueryStarted();

        billingClient.queryPurchasesAsync(params, (result, purchases) -> {
            consumeActivity.onQueryFinished();

            if (result.getResponseCode() != BillingClient.BillingResponseCode.OK || purchases == null ) {
                callback.onError(result.toString());
                return;
            }

            final var resultJsonObject = JsonHelper.purchasesToJson(purchases);
            if (resultJsonObject.isPresent()) {
                callback.onSuccess(resultJsonObject.get().toString());
            } else {
                callback.onError("Failed to prepare the resulting JSON for purchase querying.");
            }
        });
    }

    /** @noinspection unused*/
    public void ProductsRequest(
        @NonNull final String argsJson,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        logDebug("ProductsRequest: " + maskJson(argsJson));

        final var billingClient = billingClientHolder.getOrThrowIfNotReady();
        final var json = JsonHelper.parse(argsJson);
        final var products = json.map(JsonHelper::jsonToProducts);

        final var params =
            QueryProductDetailsParams
                .newBuilder()
                .setProductList(products.orElse(Collections.emptyList()))
                .build();

        billingClient.queryProductDetailsAsync(params, (result, productDetailsList) -> {
            if (result.getResponseCode() != BillingClient.BillingResponseCode.OK || productDetailsList == null ) {
                callback.onError(result.toString());
                return;
            }

            var resultJsonObject = JsonHelper.productsToJson(productDetailsList);
            if (resultJsonObject.isPresent())
                callback.onSuccess(resultJsonObject.get().toString());
            else
                callback.onError("Failed to prepare the resulting JSON for query products.");
        });
    }

    /** @noinspection unused*/
    public void Purchase(@NonNull final String argsJson) {
        logDebug("Purchase: " + maskJson(argsJson));

        final var billingClient = billingClientHolder.getOrThrowIfNotReady();

        consumeActivity.onPurchaseFlowStarted();

        final var json = JsonHelper.parse(argsJson);
        final var sku = json.map(JsonHelper::jsonToPurchaseSKU).orElse("");
        final var maybeDeveloperPayload = json.flatMap(JsonHelper::jsonToDeveloperPayload);
        final var maybeExternalTransactionId = json.flatMap(__ ->
            JsonHelper.jsonToString(__, "externalId").filter(s -> !TextUtils.isEmpty(s))
        );
        final Optional<String> maybePaymentToken = json.flatMap(__ ->
            JsonHelper.jsonToString(__, "paymentToken").filter(s -> !TextUtils.isEmpty(s))
        );
        final Optional<Integer> maybePaymentMethodId = json.flatMap(__ ->
            JsonHelper.jsonToInt(__, "paymentMethodId")
        );
        final Optional<Boolean> maybeAllowTokenOnlyFinishedStatusWithoutOrderId = json.flatMap(__ ->
            JsonHelper.jsonToBoolean(__, "allowTokenOnlyFinishedStatusWithoutOrderId")
        );
        final Optional<String> maybeExternalTransactionToken = json.flatMap(__ ->
            JsonHelper.jsonToString(__, "externalTransactionToken").filter(s -> !TextUtils.isEmpty(s))
        );

        // Only the product based flow below builds `BillingFlowParams`, the one place the token can
        // be attached. Reporting the mismatch beats creating an order that silently drops it.
        if (maybeExternalTransactionToken.isPresent() && (
            simpleMode != SimpleMode.Off || maybePaymentToken.isPresent()
        )) {
            reportPurchaseError(Error.of(
                "An external transaction token is only supported by the product based billing"
                    + " flow, which is unavailable while a payment token is used or 'SimpleMode'"
                    + " is not 'Off'"
            ).toBillingResult(), sku, JsonHelper.PurchaseFailureReason.PurchasingUnavailable);
            return;
        }

        if (simpleMode == SimpleMode.ServerTokens || maybePaymentToken.isPresent()) {
            if (maybePaymentToken.isPresent()) {
                final BillingFlowCanceller purchaseCanceller = new BillingFlowCanceller();

                purchaseCancellers.add(purchaseCanceller);

                // `launchBillingFlow` is `@UiThread`, and this runs on the Unity player thread. A cancel that arrives
                // before the post runs makes the launch report `USER_CANCELED`.
                mainThreadHandler.post(() -> {
                    BillingResult billingResult;

                    try {
                        final BillingFlowTokenParams params = BillingFlowTokenParams.newBuilder()
                            .setPaymentToken(maybePaymentToken.get())
                            .setDeveloperPayload(maybeDeveloperPayload.orElse(null))
                            .setInvokePurchasesUpdatedIfOrderIdMissingOverride(
                                maybeAllowTokenOnlyFinishedStatusWithoutOrderId.orElse(false)
                            )
                            .setCanceller(purchaseCanceller)
                            .build();
                        billingResult = billingClient.launchBillingFlow(activity, params);
                    } catch (Exception e) {
                        billingResult = Error.of(e,
                            "Failed to launch a token based billing flow (token=%s)",
                            maybePaymentToken.get()
                        ).toBillingResult();
                    }

                    if (!billingResult.isSuccessful()) {
                        purchaseCancellers.remove(purchaseCanceller);
                        reportPurchaseError(billingResult, sku, JsonHelper.PurchaseFailureReason.PurchasingUnavailable);
                    }
                });
            } else {
                reportPurchaseError(Error.of(
                    "'SimpleMode' is set to 'ServerTokens', but the token wasn't provided"
                ).toBillingResult(), sku, JsonHelper.PurchaseFailureReason.PurchasingUnavailable);
            }
        } else if (simpleMode == SimpleMode.WebShop) {
            final CompletableFuture<Either<Error, Void>> future = new CompletableFuture<>();

            if (TextUtils.isEmpty(webshopUrl)) {
                future.complete(Either.left(Error.of(
                    "Webshop billing flow mode is enabled, but webshop URL wasn't provided"
                )));
            } else if (TextUtils.isEmpty(userId)) {
                future.complete(Either.left(Error.of(
                    "Webshop billing flow mode is enabled, but user ID wasn't provided"
                )));
            } else if (TextUtils.isEmpty(redirectUrl)) {
                future.complete(Either.left(Error.of(
                    "Webshop billing flow mode is enabled, but redirect URL wasn't provided"
                )));
            } else {
                WebShop.launchBillingFlow(
                    activity,
                    webshopUrl,
                    sku,
                    userId,
                    redirectUrl,
                    future::complete
                );
            }

            if (m_purchaseCallback != null) {
                future.thenAcceptAsync(either -> {
                    mainThreadHandler.post(() -> {
                        // `Deinitialize` may have cleared the callback since the check above.
                        final IXsollaUnityBridgeJsonCallback purchaseCallback = m_purchaseCallback;
                        if (purchaseCallback == null) {
                            return;
                        }
                        either.voidFold(
                            err -> {
                                consumeActivity.onPurchaseResult();
                                purchaseCallback.onError(JsonHelper.billingResultToJson(
                                    withSkuContext(err.toBillingResult(), sku),
                                    JsonHelper.PurchaseFailureReason.PurchasingUnavailable
                                ));
                            },
                            __ -> { /* no-op on success */ }
                        );
                    });
                });
            }
        } else {
            // Registered before the query, so a cancel during it makes the launch report `USER_CANCELED`.
            final BillingFlowCanceller purchaseCanceller = new BillingFlowCanceller();

            purchaseCancellers.add(purchaseCanceller);

            final QueryProductDetailsParams params = QueryProductDetailsParams.newBuilder()
                .setProductList(Collections.singletonList(
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(sku)
                        .setProductType(BillingClient.ProductType.INAPP)
                        .build()
                ))
                .build();

            billingClient.queryProductDetailsAsync(params, (result, productDetailsList) -> {
                if (result.getResponseCode() != BillingClient.BillingResponseCode.OK || productDetailsList == null) {
                    purchaseCancellers.remove(purchaseCanceller);
                    reportPurchaseError(result, sku,
                        result.getResponseCode() == BillingClient.BillingResponseCode.ITEM_UNAVAILABLE
                            ? JsonHelper.PurchaseFailureReason.ProductUnavailable
                            : JsonHelper.PurchaseFailureReason.PurchasingUnavailable
                    );
                } else if (productDetailsList.isEmpty()) {
                    // An OK answer without the product: fail it as the store's own `ITEM_UNAVAILABLE` above would.
                    purchaseCancellers.remove(purchaseCanceller);
                    reportPurchaseError(BillingResult.newBuilder()
                        .setResponseCode(BillingClient.BillingResponseCode.ITEM_UNAVAILABLE)
                        .setDebugMessage("No product details were returned for the product")
                        .build(), sku, JsonHelper.PurchaseFailureReason.ProductUnavailable);
                } else {
                    BillingResult billingResult;

                    try {
                        billingResult = billingClient.launchBillingFlow(activity, BillingFlowParams.newBuilder()
                            .setProductDetailsParamsList(Collections.singletonList(
                                BillingFlowParams.ProductDetailsParams
                                    .newBuilder()
                                    .setProductDetails(productDetailsList.get(0))
                                    .build()
                            ))
                            .setDeveloperPayload(maybeDeveloperPayload.orElse(null))
                            .setExternalTransactionId(maybeExternalTransactionId.orElse(null))
                            .setExternalTransactionToken(maybeExternalTransactionToken.orElse(null))
                            .setForcePaymentMethodId(maybePaymentMethodId.orElse(null))
                            .setTrackingId(trackingId)
                            .setCanceller(purchaseCanceller)
                            .build()
                        );
                    } catch (Exception e) {
                        billingResult = Error.of(e, "Failed to launch a product based billing flow").toBillingResult();
                    }

                    if (!billingResult.isSuccessful()) {
                        purchaseCancellers.remove(purchaseCanceller);
                        reportPurchaseError(billingResult, sku, JsonHelper.PurchaseFailureReason.PurchasingUnavailable);
                    }
                }
            });
        }
    }

    /** @noinspection unused*/
    public void CancelActivePurchase(
        @NonNull final String argsJson,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        logDebug("CancelActivePurchase: " + maskJson(argsJson));

        for (final BillingFlowCanceller purchaseCanceller : purchaseCancellers) {
            if (purchaseCancellers.remove(purchaseCanceller)) {
                purchaseCanceller.cancel();

                logDebug("CancelActivePurchase: Successfully scheduled a purchase cancellation");
            }
        }
    }

    /** @noinspection unused*/
    public void Consume(
        @NonNull final String argsJson,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        logDebug("Consume: " + maskJson(argsJson));

        final var billingClient = billingClientHolder.getOrThrowIfNotReady();
        final var maybeJson = JsonHelper.parse(argsJson);
        final Optional<String> maybePurchaseToken = maybeJson.flatMap(json -> {
            try {
                return Optional.of(json.getString("receipt"));
            } catch (Exception e) {
                logError("Failed to parse the consume arguments: " + maskJson(argsJson));
                return Optional.empty();
            }
        });

        if (maybePurchaseToken.isPresent()) {
            // Validated by the purchase token parse above, which needs the same JSON.
            final JSONObject json = maybeJson.get();
            final int quantity = json.optInt("quantity", 0);
            final String sku = json.optString("sku", "");

            final ConsumeParams.Builder paramsBuilder = ConsumeParams
                .newBuilder()
                .setPurchaseToken(maybePurchaseToken.get());

            // Unset, native consumes the purchase's whole quantity, as an Event API project always does: it fails a
            // quantity other than the purchase's.
            if (inventoryConsume && quantity >= 1) {
                paramsBuilder.setQuantity(quantity);
            }

            final ConsumeParams params = paramsBuilder.build();

            if (inventoryConsume && quantity >= 1 && !TextUtils.isEmpty(sku)) {
                consumeWithOutcomeCheck(billingClient, params, sku, quantity, callback);
            } else {
                billingClient.consumeAsync(params, (result, purchaseToken_) ->
                    reportConsume(result, purchaseToken_, callback)
                );
            }
        } else {
            callback.onError("A valid purchase token is required for consumption: " + argsJson);
        }
    }

    /**
     * Consumes from the user's inventory, reading the SKU's quantity before the consume and, when the consume's
     * outcome is unknown, again after it.
     * <p>
     * Native consumes inventory at most once: a {@code 5xx} or a connection lost after the request was written is
     * answered with an unknown outcome, and since native consumes by SKU, a blind retry after a consume that did land
     * consumes another unit the user owns. With the outcome unknown this reports both quantities and whether anything
     * else touched the SKU's quantity meanwhile, and the C# side decides whether the consume landed
     * ({@code XsollaConsumeOutcomeCheckAndroid}). Any other answer is reported as {@link #reportConsume} does.
     */
    private void consumeWithOutcomeCheck(
        @NonNull final BillingClient billingClient,
        @NonNull final ConsumeParams params,
        @NonNull final String sku,
        final int quantity,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        final ConsumeWindow window = consumeActivity.start(sku);

        querySkuQuantity(billingClient, sku, maybeQuantityBefore -> {
            try {
                billingClient.consumeAsync(params, (result, purchaseToken_) -> {
                    if (isConsumeOutcomeUnknown(result)) {
                        logError("Consume: the outcome is unknown, reading the inventory again (sku=" + sku +
                            " quantity=" + quantity + "): " + result
                        );

                        mainThreadHandler.postDelayed(() ->
                            querySkuQuantity(billingClient, sku, maybeQuantityAfter -> {
                                final boolean isOtherConsumeOverlapped = consumeActivity.isOtherConsumeOverlapped(window);
                                final boolean isPurchaseOverlapped = consumeActivity.isPurchaseOverlapped(window);

                                consumeActivity.finish(window);

                                callback.onError(JsonHelper.consumeOutcomeUnknownToJson(
                                    result,
                                    quantity,
                                    maybeQuantityBefore,
                                    maybeQuantityAfter,
                                    isOtherConsumeOverlapped,
                                    isPurchaseOverlapped
                                ));
                            }),
                            CONSUME_OUTCOME_CHECK_DELAY_MILLIS
                        );
                    } else {
                        consumeActivity.finish(window);

                        reportConsume(result, purchaseToken_, callback);
                    }
                });
            } catch (final Exception e) {
                // Thrown before native took the consume, so it sent nothing.
                consumeActivity.finish(window);

                callback.onError("Failed to start the consume (sku=" + sku + " quantity=" + quantity + "): " + e);
            }
        });
    }

    /**
     * Whether a consume's answer may hide a consume that landed.
     * <p>
     * Native marks the at-most-once answer only through package-private state and the opening of its debug message,
     * so it is told by its public signals: {@link BillingClient.BillingResponseCode#ERROR} that is not recoverable.
     * This also takes in non-recoverable errors whose consume provably sent nothing, such as an expired access token;
     * the C# side tells those apart by the message and reports them as failed, as before, unless the inventory shows
     * the consume landed.
     */
    private static boolean isConsumeOutcomeUnknown(@NonNull final BillingResult result) {
        return result.getResponseCode() == BillingClient.BillingResponseCode.ERROR && !result.isRecoverable();
    }

    /**
     * Reports a consume's answer to C#: the consumed purchase token, or the result's text on failure.
     * <p>
     * A quantity above the purchase's ({@link BillingClient.BillingResponseCode#DEVELOPER_ERROR}) or a partial
     * consume in an Event API project ({@link BillingClient.BillingResponseCode#FEATURE_NOT_SUPPORTED}) sent
     * nothing and fails the same way on every attempt, so neither is checked against the inventory.
     */
    private static void reportConsume(
        @NonNull final BillingResult result,
        @Nullable final String purchaseToken,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        if (result.getResponseCode() != BillingClient.BillingResponseCode.OK) {
            callback.onError(result.toString());
        } else {
            final Optional<JSONObject> resultJsonObject = JsonHelper.consumeToJson(purchaseToken);

            if (resultJsonObject.isPresent()) {
                callback.onSuccess(resultJsonObject.get().toString());
            } else {
                callback.onError("Failed to prepare the resulting JSON for consume.");
            }
        }
    }

    /**
     * Reads the total quantity of {@code sku} in the user's purchases, empty when the query fails or may have been
     * answered with an older one's answer.
     * <p>
     * Native answers a query sent while another one is pending with that one's answer, which may show the inventory
     * as it was before the consume or a purchase took effect. Such a read is not trusted, which leaves the consume's
     * outcome unresolved rather than misread.
     */
    private void querySkuQuantity(
        @NonNull final BillingClient billingClient,
        @NonNull final String sku,
        @NonNull final Consumer<Optional<Integer>> onQuantity
    ) {
        final QueryPurchasesParams params = QueryPurchasesParams
            .newBuilder()
            .setProductType(BillingClient.ProductType.INAPP)
            .build();

        final boolean isOtherQueryInFlight = consumeActivity.onQueryStarted();

        try {
            billingClient.queryPurchasesAsync(params, (result, purchases) -> {
                consumeActivity.onQueryFinished();

                if (result.getResponseCode() != BillingClient.BillingResponseCode.OK || purchases == null) {
                    logError("Consume: failed to read the quantity of " + sku + ": " + result);

                    onQuantity.accept(Optional.empty());
                } else if (isOtherQueryInFlight) {
                    logDebug("Consume: the quantity of " + sku + " may predate the consume, the read was sent while " +
                        "another purchases query was pending"
                    );

                    onQuantity.accept(Optional.empty());
                } else {
                    onQuantity.accept(Optional.of(skuQuantity(purchases, sku)));
                }
            });
        } catch (final Exception e) {
            consumeActivity.onQueryFinished();
            logError("Consume: failed to read the quantity of " + sku + ": " + e);

            onQuantity.accept(Optional.empty());
        }
    }

    /**
     * The total quantity of the purchases whose product is {@code sku}.
     * <p>
     * Summed over every row, since native may restore one inventory item as several rows (one per unit below 100
     * units by default).
     */
    static int skuQuantity(@NonNull final List<Purchase> purchases, @NonNull final String sku) {
        return purchases
            .stream()
            .filter(purchase -> {
                final List<String> products = purchase.getProducts();

                return !products.isEmpty() && sku.equals(products.get(0));
            })
            .mapToInt(Purchase::getQuantity)
            .sum();
    }

    public void Validate(
        @NonNull final String argsJson,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        logDebug("Validate: " + maskJson(argsJson));

        final var billingClient = billingClientHolder.getOrThrowIfNotReady();
        final var maybeJson = JsonHelper.parse(argsJson);
        final var maybePurchaseTokenWithNeedValidation = maybeJson.flatMap(json -> Optional
            .of(json.optString("receipt", ""))
            .filter(receiptStr -> !TextUtils.isEmpty(receiptStr))
            .flatMap(receiptStr -> Optional
                .of(json.optString("orderStatus", ""))
                .map(orderStatusStr -> {
                    final var needValidation = TextUtils.isEmpty(orderStatusStr) ||
                        orderStatusStr.compareToIgnoreCase("restored") != 0;
                    return Pair.create(receiptStr, needValidation);
                })
            )
        );

        if (maybePurchaseTokenWithNeedValidation.isPresent()) {
            final var purchaseTokenWithNeedValidation = maybePurchaseTokenWithNeedValidation.get();
            final var purchaseToken = purchaseTokenWithNeedValidation.first;
            final var needValidation = purchaseTokenWithNeedValidation.second;

            if (needValidation) {
                final var params = ValidateParams
                    .newBuilder()
                    .setPurchaseToken(purchaseToken)
                    .build();

                billingClient.validateAsync(params, (result, purchaseToken_) -> {
                    if (result.getResponseCode() != BillingClient.BillingResponseCode.OK) {
                        callback.onError(result.toString());
                    } else {
                        final var maybeNativeResult = JsonHelper.NativeValidateResult.parse(purchaseToken_);
                        if (maybeNativeResult.isPresent()) {
                            final var maybeResultJson = maybeNativeResult.flatMap(JsonHelper::validateToJson);
                            if (maybeResultJson.isPresent()) {
                                logDebug(String.format(
                                    Locale.getDefault(),
                                    "Purchase has been successfully validated (purchaseToken='%s')",
                                    mask(purchaseToken_)
                                ));
                                callback.onSuccess(maybeResultJson.get().toString());
                            } else {
                                callback.onError("Failed to prepare the resulting JSON for validate.");
                            }
                        } else {
                            callback.onError(
                                "Validation callback has received an invalid " +
                                "purchase token, yet there was no error."
                            );
                        }
                    }
                });
            } else {
                logDebug(String.format(
                    Locale.getDefault(),
                    "Validation has automatically succeeded for a restored " +
                        "purchase (purchaseToken='%s')",
                    mask(purchaseToken)
                ));
                final var maybeResultJson = JsonHelper.NativeValidateResult
                    .parse(purchaseToken)
                    .flatMap(JsonHelper::validateToJson)
                    .map(JSONObject::toString);
                if (maybeResultJson.isPresent()) {
                    callback.onSuccess(maybeResultJson.get());
                } else {
                    callback.onError("Failed to parse the validation result: " + purchaseToken);
                }
            }
        } else {
            callback.onError("Validation requires a valid purchase token.");
        }
    }

    /** @noinspection unused*/
    public void Deinitialize(
        @NonNull final String argsJson,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        logDebug("Deinitialize");

        m_stateCallback = null;
        m_purchaseCallback = null;

        billingClientHolder.shutdown();

        callback.onSuccess("");
    }

    public void GetAccessToken(
        @NonNull final String argsJson,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        logDebug("GetAccessToken: " + maskJson(argsJson));

        final var billingClient = billingClientHolder.getOrThrowIfNotReady();
        final HandedJwt handedAtRead = handedJwt.get();

        billingClient.getAuthenticationToken((billingResult, authToken) -> {
            logDebug(String.format(Locale.getDefault(),
                "GetAccessToken: Response: BillingResult=%s Token='%s'",
                billingResult, authToken != null ? mask(authToken.getValue().toString()) : ""
            ));

            final var maybeJson = Optional
                .ofNullable(authToken)
                .filter(__ -> billingResult.isSuccessful())
                .map(authToken_ -> {
                    if (handedAtRead != null &&
                        !handedAtRead.jwt.getToken().equals(authToken_.getValue().toString())) {
                        // The native SDK answered with a JWT handed over after this read was issued, or with
                        // the one an authentication still in flight held before the last hand-over.
                        logDebug(String.format(Locale.getDefault(),
                            "GetAccessToken: answering the JWT current when the read was issued (token='%s')",
                            mask(handedAtRead.jwt.getToken())
                        ));
                        return handedAtRead.jwt.toAuthToken();
                    } else {
                        return authToken_;
                    }
                })
                .flatMap(authToken_ -> JsonHelper.tokenToJson(authToken_.getValue()))
                .map(JSONObject::toString);

            if (maybeJson.isPresent()) {
                final var jsonStr = maybeJson.get();
                logDebug("GetAccessToken: Response: Json=\n" + maskJson(jsonStr));
                callback.onSuccess(jsonStr);
            } else {
                callback.onError(billingResult.toString());
            }
        });
    }

    public void UpdateAccessToken(
        @NonNull final String argsJson, // just token
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        logDebug("UpdateAccessToken: " + mask(argsJson));

        final JWTRefresher jwtRefresher_ = jwtRefresher.get();
        if (jwtRefresher_ != null) {
            JWT.parse(argsJson).voidFold(
                // Left.
                err -> {
                    callback.onError("Failed to update access token: " + err.toString());
                },
                // Right.
                jwt -> {
                    handedJwt.updateAndGet(handed ->
                        handed != null && handed.refresher == jwtRefresher_
                            ? new HandedJwt(jwtRefresher_, jwt)
                            : handed
                    );
                    jwtRefresher_.update(jwt);

                    callback.onSuccess("");
                }
            );
        } else {
            callback.onError("Access token update is not supported for current authentication method.");
        }
    }

    public void LoginWithSocialAccount(
        @NonNull final String argsJson,
        @Nullable final String provider,
        @Nullable final String accountToken,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    )
    {
        logDebug("LoginWithSocialAccount: args=" + maskJson(argsJson));
        logDebug("LoginWithSocialAccount: provider=" + provider);
        logDebug("LoginWithSocialAccount: accountToken=" + mask(accountToken));

        final CompletableFuture<LoginResult> future = new CompletableFuture<>();

        CompletableFuture.runAsync(() -> {
            final Optional<Config.Integration.Xsolla.Authentication> maybeAuthConfig =
                JsonHelper.parse(argsJson)
                    .flatMap(JsonHelper::jsonToConfig)
                    .flatMap(config -> {
                        final Config.Integration integration = config.getIntegration();
                        if (integration instanceof Config.Integration.Xsolla) {
                            return Optional.of(((Config.Integration.Xsolla) integration).getAuthentication());
                        } else {
                            return Optional.empty();
                        }
                    });

            if (maybeAuthConfig.isPresent()) {
                final Config.Integration.Xsolla.Authentication authConfig = maybeAuthConfig.get();

                final Optional<LoginUtils.SocialProvider> maybeSocialProvider =
                    Optional.ofNullable(provider).flatMap(provider_ ->
                        LoginUtils.SocialProvider.parse(provider_).asRight()
                    );

                if (maybeSocialProvider.isPresent()) {
                    final LoginUtils.SocialProvider socialProvider = maybeSocialProvider.get();

                    final Optional<String> maybeSocialAccessToken = Optional
                        .ofNullable(accountToken)
                        .filter(str -> !TextUtils.isEmpty(str));

                    if (maybeSocialAccessToken.isPresent()) {
                        final String socialAccessToken = maybeSocialAccessToken.get();

                        final CompletableFuture<Either<Error, LoginInfo>> loginFuture = new CompletableFuture<>();

                        final Optional<Config.Integration.Xsolla.Authentication.ForOAuth2> maybeForOAuth2 = authConfig.asForOAuth2();

                        if (maybeForOAuth2.isPresent()) {
                            final Config.Integration.Xsolla.Authentication.ForOAuth2 forOAuth2 = maybeForOAuth2.get();

                            LoginUtils.loginWithSocialTokenAsync(
                                socialProvider, socialAccessToken, forOAuth2.getOAuth2ClientId(),
                                loginFuture::complete
                            );
                        } else {
                            final Optional<Config.Integration.Xsolla.Authentication.ForAutoJWT> maybeForAutoJWT = authConfig.asForAutoJWT();
                            if (maybeForAutoJWT.isPresent()) {
                                final Config.Integration.Xsolla.Authentication.ForAutoJWT forAutoJWT = maybeForAutoJWT.get();

                                LoginUtils.loginWithSocialTokenAsync(
                                    socialProvider, socialAccessToken, forAutoJWT.getLoginUuid(),
                                    loginFuture::complete
                                );
                            } else {
                                loginFuture.complete(Either.left(Error.of(
                                    "Unsupported authentication method, cannot perform social access token login (method=%s)",
                                    authConfig.getClass().getSimpleName()
                                )));
                            }
                        }

                        loginFuture.thenAcceptAsync(either ->
                            future.complete(either.fold(
                                // Left.
                                err -> new LoginResult.Failure(err.toString()),
                                // Right.
                                LoginResult.Success::of
                            ))
                        );
                    } else {
                        future.complete(new LoginResult.Failure(
                            "Social access token is invalid"
                        ));
                    }
                } else {
                    future.complete(new LoginResult.Failure(
                        String.format(Locale.getDefault(),
                            "Invalid social provider (name=%s)", provider
                        ))
                    );
                }
            } else {
                future.complete(new LoginResult.Failure(
                    "No valid authentication configuration provided"
                ));
            }
        });

        future.thenAcceptAsync(result ->
            mainThreadHandler.post(() -> result.voidFold(
                success -> {
                    try {
                        callback.onSuccess(success.toJson(true).toString());
                    } catch (Exception e) {
                        callback.onError(String.format(Locale.getDefault(),
                            "Failed to convert authentication data to JSON: %s", e
                        ));
                    }
                },
                failure -> callback.onError(failure.msg)
            ))
        );
    }

    /**
     * Signs the user in with a username or email and a password, answering the session, or the error as
     * {@link JsonHelper#createPasswordErrorJson} encodes it.
     * <p>
     * One session at a time: a success signs the user out of the widget session, whose failure is only logged, and
     * routes later restores, renewals and sign-outs to the password session. A {@code ClearToken} that runs meanwhile
     * discards the new session, so the sign-in then answers an error and records nothing. Neither the username nor the
     * password is logged.
     */
    public void LoginWithPassword(
        @NonNull final String argsJson,
        @NonNull final String username,
        @NonNull final String password,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        logDebug("LoginWithPassword: " + maskJson(argsJson));

        final long generation = loginSessionKinds.getGeneration();
        final var maybeJson = JsonHelper.parse(argsJson);
        final var maybeArgs = maybeJson.flatMap(JsonHelper::parsePasswordSessionArgs);

        if (maybeArgs.isPresent()) {
            final var args = maybeArgs.get();

            LoginXsollaPassword.signIn(activity, args, username, password, either -> either.voidFold(
                err -> callback.onError(JsonHelper.passwordErrorToJson(err)),
                loginInfo -> {
                    if (loginSessionKinds.record(args, LoginSessionKinds.Kind.PASSWORD, generation)) {
                        maybeJson.flatMap(JsonHelper::parseWidgetSessionArgs).ifPresent(widgetArgs ->
                            LoginXsollaWidget.signOut(activity, widgetArgs, signOut -> signOut.ifLeft(err ->
                                logError("[LoginWithPassword] Failed to sign out of the widget session: " + err)
                            ))
                        );

                        try {
                            callback.onSuccess(LoginResult.Success.of(loginInfo).toJson(true).toString());
                        } catch (Exception e) {
                            callback.onError(JsonHelper.createPasswordErrorJson(
                                "Failed to convert authentication data to JSON: " + e,
                                JsonHelper.PasswordFailureReason.Other
                            ));
                        }
                    } else {
                        callback.onError(JsonHelper.createPasswordErrorJson(
                            "The sign-in was discarded: ClearToken signed the user out while it ran",
                            JsonHelper.PasswordFailureReason.Other
                        ));
                    }
                }
            ));
        } else {
            mainThreadHandler.post(() -> callback.onError(JsonHelper.createPasswordErrorJson(
                "No valid authentication configuration provided: the settings need a login ID and an OAuth 2.0 client ID",
                JsonHelper.PasswordFailureReason.Other
            )));
        }
    }

    public void LoginWithWidget(
        @NonNull final String argsJson,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        LoginWithWidgetImpl(
            argsJson, LoginXsollaWidget.OpenMode.SilentWithInteractiveFallback, "LoginWithWidget", callback
        );
    }

    public void LoginSilently(
        @NonNull final String argsJson,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        LoginWithWidgetImpl(argsJson, LoginXsollaWidget.OpenMode.Silent, "LoginSilently", callback);
    }

    public void RefreshToken(
        @NonNull final String argsJsonStr,
        @NonNull final String loginInfoJsonStr,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        logDebug("RefreshToken: args=" + maskJson(argsJsonStr));
        logDebug("RefreshToken: loginInfo=" + maskJson(loginInfoJsonStr));

        final var future = new CompletableFuture<LoginResult>();

        CompletableFuture.runAsync(() -> {
            final var maybePasswordArgs = JsonHelper.parse(argsJsonStr)
                .flatMap(JsonHelper::parsePasswordSessionArgs)
                .filter(loginSessionKinds::isPassword);

            if (maybePasswordArgs.isPresent()) {
                final var passwordArgs = maybePasswordArgs.get();
                final var maybeLoginInfo = JsonHelper.parseLoginInfo(loginInfoJsonStr);

                if (maybeLoginInfo.isPresent()) {
                    LoginXsollaPassword.refreshToken(maybeLoginInfo.get(), activity, passwordArgs, either ->
                        future.complete(either.fold(
                            err -> {
                                if (err == LoginXsollaPassword.SIGN_IN_REQUIRED) {
                                    loginSessionKinds.forget(passwordArgs);
                                }
                                return new LoginResult.Failure(err.toString());
                            },
                            LoginResult.Success::of
                        ))
                    );
                } else {
                    future.complete(new LoginResult.Failure(
                        "No valid authentication configuration provided."
                    ));
                }
            } else {
                final var maybeArgsWithLoginInfo = JsonHelper.parse(argsJsonStr)
                    .flatMap(JsonHelper::parseLoginWidgetArgs)
                    .flatMap(args -> JsonHelper.parseLoginInfo(loginInfoJsonStr).map(loginInfo ->
                        Pair.create(args, loginInfo)
                    ));

                if (maybeArgsWithLoginInfo.isPresent()) {
                    final var argsWithLoginInfo = maybeArgsWithLoginInfo.get();

                    LoginXsollaWidget.refreshToken(
                        argsWithLoginInfo.second,
                        activity,
                        argsWithLoginInfo.first,
                        true,
                        either -> future.complete(either.fold(
                            // Error.
                            err -> new LoginResult.Failure(err.toString()),
                            // Success.
                            LoginResult.Success::of
                        ))
                    );
                } else {
                    future.complete(new LoginResult.Failure(
                        "No valid authentication configuration provided."
                    ));
                }
            }
        });

        future.thenAcceptAsync(result ->
            mainThreadHandler.post(() -> result.voidFold(
                success -> {
                    try {
                        callback.onSuccess(success.toJson(true).toString());
                    } catch (Exception e) {
                        callback.onError("Failed to refresh token:\n" + e);
                    }
                },
                failure -> callback.onError(failure.msg)
            ))
        );
    }

    public void ClearToken(
        @NonNull final String argsJson,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        logDebug(String.format(Locale.getDefault(),
            "[ClearToken] Clearing token (args='%s')..",
            maskJson(argsJson)
        ));

        final var maybeJson = JsonHelper.parse(argsJson);
        final var maybeWidgetArgs = maybeJson.flatMap(JsonHelper::parseWidgetSessionArgs);
        final var maybePasswordArgs = maybeJson.flatMap(JsonHelper::parsePasswordSessionArgs);

        loginSessionKinds.clear(maybePasswordArgs.orElse(null));

        if (!maybeWidgetArgs.isPresent() && !maybePasswordArgs.isPresent()) {
            logDebug("[ClearToken] The configuration names no session, so there is none to sign out of");
        }

        final CompletableFuture<Optional<String>> widgetSignOut = maybeWidgetArgs.isPresent()
            ? signOutFailure("widget", answer -> LoginXsollaWidget.signOut(activity, maybeWidgetArgs.get(), answer))
            : CompletableFuture.completedFuture(Optional.empty());
        final CompletableFuture<Optional<String>> passwordSignOut = maybePasswordArgs.isPresent()
            ? signOutFailure("password", answer -> LoginXsollaPassword.signOut(activity, maybePasswordArgs.get(), answer))
            : CompletableFuture.completedFuture(Optional.empty());

        widgetSignOut
            .thenCombine(passwordSignOut, (widgetFailure, passwordFailure) -> Stream.of(widgetFailure, passwordFailure)
                .filter(Optional::isPresent)
                .map(Optional::get)
                .collect(Collectors.joining("\n"))
            )
            .thenAcceptAsync(failures -> {
                if (failures.isEmpty()) {
                    callback.onSuccess(XsollaUnityBridgeJsonCallbackUtil.EMPTY_RESULT);
                } else {
                    callback.onError(failures);
                }
            }, mainThreadHandler::post);
    }

    /**
     * Runs the native sign-out {@code signOut} of the {@code session} session, answering its failure, or empty once the
     * user is signed out of it on this device.
     * <p>
     * An error means the session is still saved: a sign-out whose server revoke alone fails is answered as success, the
     * native SDK logging the failure as a warning.
     */
    @NonNull
    private static CompletableFuture<Optional<String>> signOutFailure(
        @NonNull final String session, @NonNull final Consumer<Consumer<Either<Error, Unit>>> signOut
    ) {
        final var future = new CompletableFuture<Optional<String>>();

        signOut.accept(either -> future.complete(either.fold(
            err -> {
                logError("[ClearToken] Failed to sign out of the " + session + " session: " + err);
                return Optional.of("Failed to sign out of the " + session + " session: " + err);
            },
            unit -> Optional.empty()
        )));

        return future;
    }

    public static String GetInstallerPackageName(@NonNull final Context context) {
        return IntegrationUtils.getInstallerPackageName(context).getRightOr("");
    }

    public static boolean IsInstallerPackageName(
        @NonNull final Context context, @NonNull final String packageName
    ) {
        return IntegrationUtils.isInstallerPackageName(context, packageName);
    }

    public static boolean IsInstalledFromGooglePlayStore(@NonNull final Context context) {
        return IntegrationUtils.isInstalledFromGooglePlayStore(context);
    }

    public static boolean IsGooglePlayStoreInstalled(@NonNull final Context context) {
        return IntegrationUtils.isGooglePlayStoreInstalled(context);
    }

    public static void QueryGooglePlayCountryCodeAsync(
        @NonNull final Context context,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        IntegrationUtils.queryGooglePlayCountryCodeAsync(context, either -> {
            either.voidFold(
                // Left.
                err -> {
                    callback.onError(err.toString());
                },
                // Right
                callback::onSuccess
            );
        });
    }

    @Override
    public void onPurchasesUpdated( @NonNull final BillingResult result, @Nullable final List<Purchase> purchases ) {
        consumeActivity.onPurchaseResult();

        // Runs on the main looper, so `Deinitialize` on the Unity thread may have cleared the callback already.
        final IXsollaUnityBridgeJsonCallback purchaseCallback = m_purchaseCallback;
        if (purchaseCallback == null) {
            logDebug("onPurchasesUpdated: dropped, the store is deinitialized");
            return;
        }

        if (result.getResponseCode() != BillingClient.BillingResponseCode.OK || purchases == null) {
            purchaseCallback.onError(JsonHelper.billingResultToJson(result, null));
            return;
        }

        final var resultJsonObject = JsonHelper.purchasesToJson(purchases);
        if (resultJsonObject.isPresent()) {
            purchaseCallback.onSuccess(resultJsonObject.get().toString());
        } else {
            purchaseCallback.onError(JsonHelper.billingResultToJson(
                Error.of("Failed to prepare the resulting JSON for purchase.").toBillingResult(),
                null
            ));
        }
    }

    /**
     * Signs the user in for {@code LoginWithWidget} and {@code LoginSilently}, by the password session where the user last
     * signed in with a password, or else through the widget opened in {@code openMode}.
     * <p>
     * A password session is only restored. When none is saved any more, {@code LoginSilently} answers that error, and
     * {@code LoginWithWidget} goes on with the widget. A widget success records a widget session and signs the user out
     * of the password session, whose failure is only logged.
     */
    private void LoginWithWidgetImpl(
        @NonNull final String argsJson,
        @NonNull final LoginXsollaWidget.OpenMode openMode,
        @NonNull final String logTag,
        @NonNull final IXsollaUnityBridgeJsonCallback callback
    ) {
        logDebug("LoginWithWidget: " + maskJson(argsJson));

        final long generation = loginSessionKinds.getGeneration();
        final var future = new CompletableFuture<LoginResult>();

        CompletableFuture.runAsync(() -> {
            final var maybePasswordArgs = JsonHelper.parse(argsJson).flatMap(JsonHelper::parsePasswordSessionArgs);

            if (maybePasswordArgs.isPresent() && loginSessionKinds.isPassword(maybePasswordArgs.get())) {
                final var passwordArgs = maybePasswordArgs.get();

                LoginXsollaPassword.restore(activity, passwordArgs, either -> either.voidFold(
                    err -> {
                        if (err != LoginXsollaPassword.SIGN_IN_REQUIRED) {
                            future.complete(new LoginResult.Failure(err.toString()));
                        } else if (openMode == LoginXsollaWidget.OpenMode.Silent) {
                            loginSessionKinds.forget(passwordArgs);
                            future.complete(new LoginResult.Failure(err.toString()));
                        } else {
                            logDebug("[" + logTag + "] No password session is saved any more, signing in through the widget");
                            loginSessionKinds.forget(passwordArgs);
                            CompletableFuture.runAsync(() ->
                                signInWithWidget(argsJson, openMode, maybePasswordArgs, generation, future)
                            );
                        }
                    },
                    loginInfo -> future.complete(LoginResult.Success.of(loginInfo))
                ));
            } else {
                signInWithWidget(argsJson, openMode, maybePasswordArgs, generation, future);
            }
        });

        future.thenAcceptAsync(result ->
            mainThreadHandler.post(() -> result.voidFold(
                success -> {
                    try {
                        callback.onSuccess(success.toJson(true).toString());
                    } catch (Exception e) {
                        callback.onError(String.format(Locale.getDefault(),
                            "Failed to convert authentication data to JSON: %s", e
                        ));
                    }
                },
                failure -> callback.onError(failure.msg)
            ))
        );
    }

    /**
     * Signs the user in through the widget opened in {@code openMode}, completing {@code future}.
     * <p>
     * A success records a widget session for the client of {@code maybePasswordArgs} and signs the user out of its
     * password session, unless a {@code ClearToken} ran after {@code generation} began.
     */
    private void signInWithWidget(
        @NonNull final String argsJson,
        @NonNull final LoginXsollaWidget.OpenMode openMode,
        @NonNull final Optional<LoginXsollaPassword.Args> maybePasswordArgs,
        final long generation,
        @NonNull final CompletableFuture<LoginResult> future
    ) {
        final var maybeArgs = JsonHelper.parse(argsJson)
            .flatMap(JsonHelper::parseLoginWidgetArgs)
            .map(args -> args.withOpenMode(openMode));

        if (maybeArgs.isPresent()) {
            LoginXsollaWidget.start(activity, maybeArgs.get(), either -> either.voidFold(
                err -> future.complete(new LoginResult.Failure(err.toString())),
                loginInfo -> {
                    if (maybePasswordArgs.isPresent()
                        && loginSessionKinds.record(maybePasswordArgs.get(), LoginSessionKinds.Kind.WIDGET, generation)
                    ) {
                        LoginXsollaPassword.signOut(activity, maybePasswordArgs.get(), signOut -> signOut.ifLeft(err ->
                            logError("[LoginWithWidget] Failed to sign out of the password session: " + err)
                        ));
                    }
                    future.complete(LoginResult.Success.of(loginInfo));
                }
            ));
        } else {
            future.complete(new LoginResult.Failure(
                "No valid authentication configuration provided."
            ));
        }
    }

    /** Package-private for the add-on packages' bridges in this Java package. */
    static final class JsonHelper {
        public enum PaymentEventType {
            Opened,
            Loaded,
            Completed,
            Cancelled
        }

        /**
         * Why a purchase failed before the payment UI, for the {@code reason} key of the error JSON.
         * <p>
         * Each name must be exactly a value's name in the Unity side's {@code XsollaPurchasingFailureReason}, which ignores
         * any other name. A {@code USER_CANCELED} result may carry one too: its {@code Cancelled} code wins there.
         */
        public enum PurchaseFailureReason {
            ProductUnavailable,
            PurchasingUnavailable
        }

        /**
         * Why a password sign-in failed, for the {@code reason} key of its error JSON.
         * <p>
         * Each name must be exactly a value's name in the Unity side's {@code XsollaLoginPasswordErrorReason}; the Unity
         * side reads any other name as {@code Other}.
         */
        public enum PasswordFailureReason {
            Other,
            WrongUsernameOrPassword,
            AccountNotConfirmed,
            CaptchaRequired,
            AuthenticationDisabled,
            AccountBanned
        }

        @NonNull
        public static Optional<JSONObject> parse(@NonNull final String str) {
            Optional<JSONObject> parsedJson;

            try {
                parsedJson = Optional.of(new JSONObject(str.isEmpty() ? "{}" : str));
            } catch (Exception e) {
                parsedJson = Optional.empty();

                logError(String.format("Failed to parse JSON (%s)", maskJson(String.valueOf(e))));
            }

            return parsedJson;
        }

        @NonNull
        public static Optional<JSONObject> getChildObject(@NonNull final JSONObject json, @NonNull final String name) {
            Optional<JSONObject> childJson;

            try {
                final var child = json.optJSONObject(name);
                if (child != null)
                    childJson = Optional.of(child);
                else
                    childJson = Optional.empty();
            } catch (Exception e) {
                childJson = Optional.empty();

                logError(String.format("Failed to get child JSON (%s)", e));
            }

            return childJson;
        }

        public static Optional<List<String>> getStringList(
            @NonNull final JSONObject json, @NonNull final String key
        ) {
            return getStrings(json, key, ArrayList::new).map(__ -> (List<String>) __);
        }

        public static Optional<Set<String>> getStringSet(
            @NonNull final JSONObject json, @NonNull final String key
        ) {
            return getStrings(json, key, HashSet::new).map(__ -> (Set<String>) __);
        }

        public static Optional<Collection<String>> getStrings(
            @NonNull final JSONObject json, @NonNull final String key,
            @NonNull final Function<Integer, Collection<String>> createCollection
        ) {
            return Optional.ofNullable(json.optJSONArray(key))
                .flatMap(jsonArray -> {
                    final Collection<String> elements = createCollection.apply(jsonArray.length());

                    for (int i = 0; i < jsonArray.length(); ++i) {
                        final String str = jsonArray.optString(i);
                        if (str != null && !str.isBlank()) {
                            elements.add(str);
                        }
                    }

                    return elements.isEmpty() ? Optional.empty() : Optional.of(elements);
                });
        }

        @Nullable
        public static RetryPolicies parseRetryPolicies(@Nullable final JSONObject json) {
            return Optional.ofNullable(json)
                .flatMap(json_ -> {
                    try {
                        final Optional<RetryProfile> maybeDefaultRetryProfileOverride =
                            getChildObject(json_, "defaultRetryProfileOverride")
                                .flatMap(__ -> Optional.ofNullable(JsonHelper.parseRetryProfile(__)));
                        final Optional<RetryProfile> maybePendingOrderStatusQueryRetryProfileOverride =
                            getChildObject(json_, "pendingOrderStatusQueryRetryProfileOverride")
                                .flatMap(__ -> Optional.ofNullable(JsonHelper.parseRetryProfile(__)));
                        final Optional<RetryProfile> maybeCreateOrderRetryProfileOverride =
                            getChildObject(json_, "createOrderRetryProfileOverride")
                                .flatMap(__ -> Optional.ofNullable(JsonHelper.parseRetryProfile(__)));
                        final Optional<RetryProfile> maybeAuthenticateRetryProfileOverride =
                            getChildObject(json_, "authenticateRetryProfileOverride")
                                .flatMap(__ -> Optional.ofNullable(JsonHelper.parseRetryProfile(__)));
                        final Optional<RetryProfile> maybeQueryProductsRetryProfileOverride =
                            getChildObject(json_, "queryProductsRetryProfileOverride")
                                .flatMap(__ -> Optional.ofNullable(JsonHelper.parseRetryProfile(__)));
                        final Optional<RetryProfile> maybeQueryPurchasesRetryProfileOverride =
                            getChildObject(json_, "queryPurchasesRetryProfileOverride")
                                .flatMap(__ -> Optional.ofNullable(JsonHelper.parseRetryProfile(__)));
                        final Optional<RetryProfile> maybeConsumePurchasesRetryProfileOverride =
                            getChildObject(json_, "consumePurchasesRetryProfileOverride")
                                .flatMap(__ -> Optional.ofNullable(JsonHelper.parseRetryProfile(__)));

                        if (maybeDefaultRetryProfileOverride.isPresent() ||
                            maybePendingOrderStatusQueryRetryProfileOverride.isPresent() ||
                            maybeCreateOrderRetryProfileOverride.isPresent() ||
                            maybeAuthenticateRetryProfileOverride.isPresent() ||
                            maybeQueryProductsRetryProfileOverride.isPresent() ||
                            maybeQueryPurchasesRetryProfileOverride.isPresent() ||
                            maybeConsumePurchasesRetryProfileOverride.isPresent()
                        ) {
                            return Optional.of(RetryPolicies.getDefault()
                                .withDefaultRetryProfileOverride(maybeDefaultRetryProfileOverride.orElse(null))
                                .withPendingOrderStatusQueryRetryProfileOverride(maybePendingOrderStatusQueryRetryProfileOverride.orElse(null))
                                .withCreateOrderRetryProfileOverride(maybeCreateOrderRetryProfileOverride.orElse(null))
                                .withAuthenticateRetryProfileOverride(maybeAuthenticateRetryProfileOverride.orElse(null))
                                .withQueryProductsRetryProfileOverride(maybeQueryProductsRetryProfileOverride.orElse(null))
                                .withQueryPurchasesRetryProfileOverride(maybeQueryPurchasesRetryProfileOverride.orElse(null))
                                .withConsumePurchasesRetryProfileOverride(maybeConsumePurchasesRetryProfileOverride.orElse(null))
                            );
                        }

                        return Optional.empty();
                    } catch (Exception e) {
                        logDebug("Failed to parse a retry policies (json=" + json_ + ")\n" + e);
                        return Optional.empty();
                    }
                })
                .orElse(null);
        }

        @Nullable
        public static RetryProfile parseRetryProfile(@Nullable final JSONObject json) {
            return Optional.ofNullable(json)
                .flatMap(json_ -> {
                    try {
                        return Optional.of(json_.getString("type"))
                            .filter(__ -> !__.isBlank())
                            .flatMap(type -> {
                                if (type.compareToIgnoreCase("uniform") == 0) {
                                    try {
                                        final long maxNumAttempts = json_.getLong("maxNumAttempts");
                                        final long intervalMillis = json_.getLong("intervalMillis");
                                        return Optional.of(RetryProfile.uniform(
                                            PositiveInteger.create((int) maxNumAttempts).getRightOrThrow(),
                                            PositiveInteger.create((int) intervalMillis).getRightOrThrow()
                                        ));
                                    } catch (Exception e) {
                                        logDebug("Failed to parse uniform retry profile (json=" + json_ + ")\n" + e);
                                        return Optional.empty();
                                    }
                                } else if (type.compareToIgnoreCase("exponentialbackoff") == 0) {
                                    try {
                                        final long maxNumAttempts = json_.getLong("maxNumAttempts");
                                        final long baseIntervalMillis = json_.getLong("baseIntervalMillis");
                                        final long maxIntervalMillis = json_.optLong("maxIntervalMillis", 0);
                                        final long maxRandomExtraDelayMillis = json_.optLong("maxRandomExtraDelayMillis", 0);
                                        return Optional.of(RetryProfile.exponentialBackout(
                                            PositiveInteger.create((int) maxNumAttempts).getRightOrThrow(),
                                            PositiveInteger.create((int) baseIntervalMillis).getRightOrThrow(),
                                            maxIntervalMillis > 0 ? PositiveInteger.create((int) maxIntervalMillis).getRightOrThrow() : null,
                                            maxRandomExtraDelayMillis > 0 ? PositiveInteger.create((int) maxRandomExtraDelayMillis).getRightOrThrow() : null
                                        ));
                                    } catch (Exception e) {
                                        logDebug("Failed to parse uniform retry profile (json=" + json_ + ")\n" + e);
                                        return Optional.empty();
                                    }
                                } else {
                                    logDebug("Tried to a parse retry profile, but encountered " +
                                        "an unknown type '" + type + "' (json=" + json_ + ")"
                                    );
                                    return Optional.empty();
                                }
                            });
                    } catch (Exception e) {
                        logDebug("Failed to parse a retry profile (json=" + json_ + ")\n" + e);
                        return Optional.empty();
                    }
                })
                .orElse(null);
        }

        private static final class SocialProviderInfo {
            @NonNull
            private final LoginUtils.SocialProvider provider;

            @NonNull
            private final String accessToken;

            @NonNull
            public LoginUtils.SocialProvider getProvider() { return provider; }

            @NonNull
            public String getAccessToken() { return accessToken; }

            @Nullable
            public static SocialProviderInfo parse(@NonNull final JSONObject json) {
                try {
                    final String name = json.getString("name");
                    final Either<Error, LoginUtils.SocialProvider> providerEither = LoginUtils.SocialProvider.parse(name);

                    if (providerEither.isLeft()) {
                        logError(String.format(Locale.getDefault(),
                            "Failed to parse social provider name (%s): %s",
                            name, providerEither.getLeft()
                        ));
                        return null;
                    } else {
                        assert providerEither.isRight();
                        final String accessToken = json.getString("accessToken");
                        return new SocialProviderInfo(providerEither.getRight(), accessToken);
                    }
                } catch (Exception e) {
                    logError("Failed to parse social provider information (" + e + ")");
                    return null;
                }
            }

            private SocialProviderInfo(
                @NonNull final LoginUtils.SocialProvider provider, @NonNull final String accessToken
            ) {
                this.provider = provider;
                this.accessToken = accessToken;
            }
        }

        /**
         * The widget session the configuration {@code json} names by its login project and its OAuth 2.0 client.
         * <p>
         * Read from the settings alone: unlike {@link #jsonToConfig}, an access token in the configuration does not
         * hide the session, and no JWT refresher of a live store is replaced. Empty where either ID is missing or
         * invalid.
         */
        @NonNull
        public static Optional<LoginXsollaWidget.Args> parseWidgetSessionArgs(@NonNull final JSONObject json) {
            return parseSessionArgs(json, (loginUuid, oauthClientId) ->
                new LoginXsollaWidget.Args(loginUuid, oauthClientId).withLogSettings(parseLogSettings(json))
            );
        }

        /**
         * The password session the configuration {@code json} names, read as {@link #parseWidgetSessionArgs} reads the
         * widget session: from the settings alone, with the same log settings. Empty where either ID is missing or
         * invalid.
         */
        @NonNull
        public static Optional<LoginXsollaPassword.Args> parsePasswordSessionArgs(@NonNull final JSONObject json) {
            return parseSessionArgs(json, (loginUuid, oauthClientId) ->
                new LoginXsollaPassword.Args(loginUuid, oauthClientId).withLogSettings(parseLogSettings(json))
            );
        }

        /**
         * The session arguments {@code args} builds from the login project and the OAuth 2.0 client the settings of the
         * configuration {@code json} name, or empty where either ID is missing or invalid.
         */
        @NonNull
        private static <T> Optional<T> parseSessionArgs(
            @NonNull final JSONObject json, @NonNull final BiFunction<LoginUuid, OAuth2ClientId, T> args
        ) {
            return getChildObject(json, "settings").flatMap(settings ->
                LoginUuid.parse(settings.optString("loginId", "")).asRight().flatMap(loginUuid ->
                    OAuth2ClientId.parse(settings.optInt("oauthClientId", 0)).asRight()
                        .filter(oauthClientId -> oauthClientId.toInteger() > 0)
                        .map(oauthClientId -> args.apply(loginUuid, oauthClientId))
                )
            );
        }

        /**
         * The session the login token JSON {@code loginInfoJson} of the Unity side carries, its expiry read from
         * {@code expiresIn} where present. Empty where the JSON or its access token is invalid.
         */
        @NonNull
        public static Optional<LoginInfo> parseLoginInfo(@NonNull final String loginInfoJson) {
            return parse(loginInfoJson).flatMap(json -> Optional
                .ofNullable(LoginResult.Success.parseJson(json, true))
                .flatMap(loginResult -> TokenValue
                    .of(loginResult.accessToken)
                    .mapRight(authTokenValue -> new LoginInfo(
                        AuthToken.of(authTokenValue.withCustomExpiryTime(
                            ExpiryTime.ofDate(loginResult.accessTokenExpiryTime)
                        )),
                        TokenValue.of(loginResult.refreshToken)
                            .mapRight(AuthRefreshToken::of)
                            .getRightOr((AuthRefreshToken) null)
                    ))
                    .fold(
                        err -> {
                            logError(String.format(Locale.getDefault(),
                                "[RefreshToken] Failed to parse the login token:\n%s",
                                err
                            ));
                            return Optional.<LoginInfo>empty();
                        },
                        Optional::of
                    )
                )
            );
        }

        /**
         * The native log settings for the configuration {@code json}'s {@code logLevel} and {@code secretsObfuscated}.
         * <p>
         * The native SDK cannot be silenced, so {@code None}, like a missing or unknown level, logs errors only. An
         * absent {@code secretsObfuscated} means off: the C# side omits the key unless it is on.
         */
        @NonNull
        public static LogSettings parseLogSettings(@NonNull final JSONObject json) {
            final String logLevel = json.optString("logLevel", "None");
            final LogLevel nativeLogLevel;
            if (logLevel.equals("Debug")) {
                nativeLogLevel = LogLevel.VERBOSE;
            } else if (logLevel.equals("Warning")) {
                nativeLogLevel = LogLevel.WARN;
            } else {
                nativeLogLevel = LogLevel.ERROR;
            }
            return LogSettings.of()
                .withLogLevel(nativeLogLevel)
                .withSecretsObfuscated(json.optBoolean("secretsObfuscated", false));
        }

        @NonNull
        private static Optional<Config> jsonToConfig(@NonNull final JSONObject json) {
            final var settings = getChildObject(json,"settings").orElse(null);
            if (settings == null) {
                logError("settings not found");
                return Optional.empty();
            }

            final var maybeUiSettingsJson = getChildObject(settings,"uiSettings");
            final var redirectSettings = getChildObject(settings,"redirectSettings");

            final var projectId = ProjectId.parse(settings.optInt("projectId", -1));
            final var loginUuid = LoginUuid.parse(settings.optString("loginId", ""));
            final var oauthId = OAuth2ClientId.parse(settings.optInt("oauthClientId", 0))
                .flatMapRight(id -> Either.ofBoolean(id.toInteger() > 0,
                    () -> Error.of("Wrong OAuth2 client ID"),
                    () -> id
                ));
            final var token = JWT.parse(json.optString("accessToken", ""));
            final var sandbox = json.optBoolean("sandbox", false);
            final var logSettings = parseLogSettings(json);
            final var locale = json.optString("locale", "");
            final var sdkName = json.optString("sdkName", "Unity");
            final var sdkVersion = json.optString("sdkVersion", "unknown");
            final var userId = json.optString("userId", "");
            final var attributionUserId = json.optString("attributionUserId", "");
            final var installSource = json.optString("installSource", "");
            final String webhooksMode = settings.optString("webhooksMode", "");

            final Optional<SocialProviderInfo> maybeSocialProviderInfo = Optional
                .ofNullable(settings.optJSONObject("socialProvider"))
                .flatMap(json_ -> Optional.ofNullable(SocialProviderInfo.parse(json_)));

            logDebug("SDK: " + sdkName + ", " +  sdkVersion);

            maybeSocialProviderInfo.ifPresent(socialProviderInfo -> {
                logDebug(String.format(Locale.getDefault(),
                    "SocialProvider:\n  * Name: %s\n  * AccessToken: %s",
                    socialProviderInfo.getProvider().getName(),
                    mask(socialProviderInfo.getAccessToken())
                ));
            });

            final boolean fetchPersonalizedProductsOnly = json.optBoolean("fetchPersonalizedProductsOnly", true);
            final boolean fetchProductsWithGeoLocale = json.optBoolean("fetchProductsWithGeoLocale");
            final boolean skipNonExistentProductsOnQuery = json.optBoolean("skipNonExistentProductsOnQuery", true);

            final var config = Config.Common.getDefault()
                .withSandboxEnabled(sandbox)
                .withLocaleOverride(LocaleInfo.parse(locale).getRightOr((LocaleInfo) null))
                .withLogLevel(logSettings.getLogLevel())
                .withSecretsObfuscated(logSettings.isSecretsObfuscated())
                .withFetchPersonalizedProductsOnly(fetchPersonalizedProductsOnly)
                .withUseGeoLocaleOnProductQuery(fetchProductsWithGeoLocale)
                .withSkipNonExistentProductsOnQuery(skipNonExistentProductsOnQuery);

            final var backText = redirectSettings.map( s -> s.optString("redirectButtonText")).orElse("");
            final var redirectDelay = redirectSettings.map( s -> s.optInt("redirectDelay")).orElse(6);

            @Nullable final Config.Payments.Activity activity;

            switch(settings.optString("webViewType", "").toLowerCase(Locale.getDefault())) {
                case "ingame":
                    activity = Config.Payments.Activity.forWebView();
                    break;

                case "system":
                    activity = Config.Payments.Activity.forCustomTabs();
                    break;

                case "trusted": {
                    final Config.Payments.Activity.TrustedWebActivity.Image image;

                    // Android resource IDs start from 1, where 0 means `invalid ID`.
                    // https://developer.android.com/reference/android/content/res/Resources#ID_NULL
                    final int drawableId = settings.optInt("webViewSplashScreenImageDrawableIdAndroid", 0);
                    if (drawableId > 0) {
                        image = Config.Payments.Activity.TrustedWebActivity.Image.forDrawableId(drawableId);
                    } else {
                        final String filepath = settings.optString("webViewSplashScreenImageFilepath");
                        image = !TextUtils.isEmpty(filepath)
                            ? Config.Payments.Activity.TrustedWebActivity.Image.forFilepath(filepath)
                            : null;
                    }

                    activity = image != null
                        ? Config.Payments.Activity.forTrustedWebActivityWithImage(image)
                        : Config.Payments.Activity.forTrustedWebActivity();

                    break;
                }

                case "external":
                    activity = Config.Payments.Activity.forSystem();
                    break;

                // Auto.
                default:
                    activity = null;
                    break;
            }


            @Nullable final Integer activityOrientationLock;

            switch(settings.optString("webViewOrientationLock", "").toLowerCase(Locale.getDefault())) {
                case "portrait":
                    activityOrientationLock = Config.Payments.ACTIVITY_ORIENTATION_LOCK_PORTRAIT;
                    break;

                case "landscape":
                    activityOrientationLock = Config.Payments.ACTIVITY_ORIENTATION_LOCK_LANDSCAPE;
                    break;

                default:
                    activityOrientationLock = null;
                    break;
            }


            //public enum ThemeSize { Auto, Small, Medium, Large }
            Integer themeSize;
            switch(maybeUiSettingsJson.map(s -> s.optString("themeSize")).orElse("Auto"))
            {
                case "Small":
                    themeSize = Config.Payments.Theme.SIZE_SMALL;
                    break;
                case "Medium":
                    themeSize = Config.Payments.Theme.SIZE_MEDIUM;
                    break;
                case "Large":
                    themeSize = Config.Payments.Theme.SIZE_LARGE;
                    break;
                case "Auto":
                default:
                    themeSize = null;
                    break;
            }
            final var customTheme = maybeUiSettingsJson.map(s -> s.optString("customTheme")).orElse("");
            //public enum ThemeStyle { Auto,  Light, Dark, Custom }
            Config.Payments.Theme.Style themeStyle;
            switch(maybeUiSettingsJson.map(s -> s.optString("themeStyle")).orElse("Auto"))
            {
                case "Light":
                    themeStyle = Config.Payments.Theme.Style.forLight();
                    break;
                case "Dark":
                    themeStyle = Config.Payments.Theme.Style.forDark();
                    break;
                case "Custom":
                   themeStyle = Config.Payments.Theme.Style.forCustom(customTheme);
                   break;
                case "Auto":
                default:
                    themeStyle = null;
                    break;
            }

            final var themeSizeF = themeSize;
            final var themeStyleF = themeStyle;

            //public enum CloseButton {Auto, Show, Hide }
            Config.Payments.CloseButton closeButton;
            switch(settings.optString("closeButton", "Auto"))
            {
                case "Show":
                    closeButton = Config.Payments.CloseButton.show();
                    break;
                case "Hide":
                    closeButton = Config.Payments.CloseButton.hide();
                    break;
                case "Auto":
                default:
                    closeButton = null;
                    break;
            }


            final Boolean showLogoEnabled;

            {
                // public enum VisibleLogo { Auto, Show, Hide }

                final String visibleLogo = maybeUiSettingsJson
                    .map(uiSettingsJson ->
                        uiSettingsJson.optString("visibleLogo").toLowerCase()
                    )
                    .orElse("auto");

                switch (visibleLogo) {
                    case "show":
                        showLogoEnabled = true;
                        break;

                    case "hide":
                        showLogoEnabled = false;
                        break;

                    default:
                        showLogoEnabled = null;
                        break;
                }
            }

            Uri redirectUri = null;

            if (!TextUtils.isEmpty(redirectUrl)) {
                try {
                    redirectUri = Uri.parse(redirectUrl);

                    logDebug(String.format(Locale.getDefault(),
                        "Redirect URL was overridden: %s", redirectUri.toString()
                    ));
                } catch (Exception e) {
                    logDebug(String.format(Locale.getDefault(),
                        "Failed to parse redirect URL: %s", redirectUrl
                    ));
                }
            } else {
                logDebug("Redirect URL wasn't overridden, will use the defaults");
            }

            final var paymentsConfig = Config.Payments.getDefault()
                .withRedirectButtonText(backText)
                .withRedirectTimeoutSecs(redirectDelay)
                .withRedirectUrl(redirectUri)
                .withShowLogoEnabled(showLogoEnabled)
                .withTheme(theme -> theme
                    .withSize(themeSizeF)
                    .withStyle(themeStyleF)
                )
                .withActivity(activity)
                .withActivityOrientationLock(activityOrientationLock)
                .withCloseButton(closeButton)
                .withCustomUserId(userId.isEmpty() ? null : userId)
                .withAttributionUserId(attributionUserId.isEmpty() ? null : attributionUserId)
                .withInstallSource(installSource.isEmpty() ? null : installSource);

            final var analyticsConfig = Config.Analytics.getDefault()
                .withGameEngine(sdkName)
                .withGameEngineVersion(sdkVersion);

            final Config.Integration.Xsolla.Events eventsConfig;
            if (webhooksMode.toLowerCase(Locale.getDefault()).equals("eventsapi")) {
                eventsConfig = Config.Integration.Xsolla.Events
                    .newBuilder()
                    .build();
            } else {
                eventsConfig = null;
            }

            if (token.asRight().isPresent()) {
                logDebug(String.format(Locale.getDefault(),
                    "Evaluating authentication based on project ID and JWT token (access_token=%s)",
                    mask(token.mapRight(JWT::getToken).getRightOr(__ -> "n/a"))
                ));

                maybeSocialProviderInfo.ifPresent(__ -> {
                    logDebug("Social provider data has been provided, but authentication " +
                        "using a social access token is not supported when JWT token is " +
                        "supplied as well"
                    );
                });

                return token.flatMapRight(t ->
                    projectId.mapRight(pid -> {
                        logDebug(String.format(Locale.getDefault(),
                            "Authenticating based on project ID and JWT token (project_id=%d access_token=%s)",
                            pid.value, mask(t.getToken())
                        ));
                        final JWTRefresher refresher = new JWTRefresher();
                        jwtRefresher.set(refresher);
                        return new Config(config,
                            Config.Integration.forXsolla(
                                Config.Integration.Xsolla.Authentication.forJWT(pid, t, refresher)
                            ).withEvents(eventsConfig), paymentsConfig, analyticsConfig
                        );
                    })
                ).fold(
                    err -> {
                        logError(err.toString());
                        return Optional.empty();
                    },
                    Optional::of
                );
            }
            else if (oauthId.asRight().isPresent()) {
                logDebug(String.format(Locale.getDefault(),
                    "Evaluating authentication based on project ID, login ID and OAuth2 client ID (oauth2_client_id=%s)",
                    oauthId.mapRight(__ -> String.valueOf(__.toInteger())).getRightOr("n/a")
                ));

                return projectId.flatMapRight(pid ->
                    loginUuid.flatMapRight(lid ->
                        oauthId.mapRight(oid -> {
                            @NonNull final Config.Integration.Xsolla.Authentication authentication;

                            if (maybeSocialProviderInfo.isPresent()) {
                                final SocialProviderInfo socialProviderInfo = maybeSocialProviderInfo.get();

                                logDebug(String.format(Locale.getDefault(),
                                    "Authenticating using project ID, login ID, OAuth2 client ID and social " +
                                    "token (project_id=%d login_id=%s oauth2_client_id=%d social_token=%s)",
                                    pid.value, lid, oid.toInteger(), mask(socialProviderInfo.accessToken)
                                ));

                                authentication = Config.Integration.Xsolla.Authentication.forSocial(
                                    pid, lid, oid, socialProviderInfo.getProvider(), socialProviderInfo.getAccessToken()
                                );
                            } else {
                                logDebug(String.format(Locale.getDefault(),
                                    "Authenticating using project ID, login ID and OAuth2 client ID based on device ID " +
                                    "(project_id=%d login_id=%s oauth2_client_id=%d)",
                                    pid.value, lid, oid.toInteger()
                                ));

                                authentication = Config.Integration.Xsolla.Authentication.forOAuth2(pid, lid, oid);
                            }

                            return new Config(
                                config,
                                Config.Integration.forXsolla(authentication).withEvents(eventsConfig),
                                paymentsConfig,
                                analyticsConfig
                            );
                        })
                    )
                ).fold(
                    err -> {
                        logError(err.toString());
                        return Optional.empty();
                    },
                    Optional::of
                );
            }
            else {
                logDebug("Evaluating authentication based on project ID, login ID");

                return projectId
                    .flatMapRight(pid -> loginUuid.mapRight(luuid -> {
                        @NonNull final Config.Integration.Xsolla.Authentication authentication;

                        if (maybeSocialProviderInfo.isPresent()) {
                            final SocialProviderInfo socialProviderInfo = maybeSocialProviderInfo.get();

                            logDebug(String.format(Locale.getDefault(),
                                "Authenticating using project ID, login ID and social " +
                                "token (project_id=%d login_id=%s social_token=%s)",
                                pid.value, luuid, mask(socialProviderInfo.accessToken)
                            ));

                            authentication = Config.Integration.Xsolla.Authentication.forSocial(
                                pid, luuid, socialProviderInfo.getProvider(), socialProviderInfo.getAccessToken()
                            );
                        } else {
                            logDebug(String.format(Locale.getDefault(),
                                "Authenticating using project ID, login ID based on device ID " +
                                "(project_id=%d login_id=%s)",
                                pid.value, luuid
                            ));

                            authentication = Config.Integration.Xsolla.Authentication.forAutoJWT(pid, luuid);
                        }

                        return new Config(
                            config,
                            Config.Integration.forXsolla(authentication).withEvents(eventsConfig),
                            paymentsConfig,
                            analyticsConfig
                        );
                    }))
                    .fold(
                        err -> {
                            logError(err.toString());
                            return Optional.empty();
                        },
                        Optional::of
                    );
            }
        }

        private static boolean jsonToDebug(@NonNull final JSONObject json) {
            return json.optBoolean("sandbox", false);
        }

        private static String jsonToLog(@NonNull final JSONObject json) {
            return json.optString("logLevel", "");
        }

        @NonNull
        private static String jsonToProductType(@NonNull final JSONObject json) {
            return json.optString("sku_type", BillingClient.ProductType.INAPP).toLowerCase();
        }

        @NonNull
        private static List<QueryProductDetailsParams.Product> jsonToProducts(@NonNull final JSONObject json) {
            List<QueryProductDetailsParams.Product> products = Collections.emptyList();

            try {
                final var jsonArray = json.optJSONArray("products");
                if (jsonArray != null) {
                    products = new ArrayList<>(jsonArray.length());

                    for (int i = 0; i < jsonArray.length(); ++i) {
                        products.add(
                            QueryProductDetailsParams.Product
                            .newBuilder()
                            .setProductId(jsonArray.getString(i))
                            .setProductType(BillingClient.ProductType.INAPP)
                            .build()
                        );
                    }
                }
            } catch (Exception e) {
                logError(e.toString());
            }

            return products;
        }

        @NonNull
        private static String jsonToPurchaseSKU(@NonNull final JSONObject json) {
            return json.optString("sku", "");
        }

        @NonNull
        private static Optional<String> jsonToDeveloperPayload(@NonNull final JSONObject jsonObject) {
            return jsonToString(jsonObject, "developerPayload");
        }

        @NonNull
        private static Optional<String> jsonToString(
            @NonNull final JSONObject jsonObject, @NonNull final String key
        ) {
            try {
                return Optional.of(jsonObject.getString(key));
            } catch (Exception e) {
                return Optional.empty();
            }
        }

        @NonNull
        private static Optional<Integer> jsonToInt(
            @NonNull final JSONObject jsonObject, @NonNull final String key
        ) {
            try {
                return Optional.of(jsonObject.getInt(key));
            } catch (Exception e) {
                return Optional.empty();
            }
        }

        @NonNull
        private static Optional<Boolean> jsonToBoolean(
            @NonNull final JSONObject jsonObject, @NonNull final String key
        ) {
            try {
                return Optional.of(jsonObject.getBoolean(key));
            } catch (Exception e) {
                return Optional.empty();
            }
        }

        @NonNull
        private static Optional<JSONObject> productToJson(@NonNull final ProductDetails product) {
            JSONObject resultJsonObject;

            try {
                resultJsonObject =
                    new JSONObject()
                    .put("sku", product.getProductId())
                    .put("title", product.getTitle())
                    .put("description", product.getDescription())
                    // getPriceAmountMicros()     — base price, no discounts
                    // getFullPriceAmountMicros() — final price after discounts
                    .put("price", product.getOneTimePurchaseOfferDetails() != null
                        ? product.getOneTimePurchaseOfferDetails().getPriceAmountMicros()
                        : 0L
                    )
                    .put("priceWithDiscount", product.getOneTimePurchaseOfferDetails() != null
                        ? product.getOneTimePurchaseOfferDetails().getFullPriceAmountMicros()
                        : 0L
                    )
                    .put("priceWithoutDiscount", product.getOneTimePurchaseOfferDetails() != null
                        ? product.getOneTimePurchaseOfferDetails().getPriceAmountMicros()
                        : 0L
                    )
                    .put("currency", product.getOneTimePurchaseOfferDetails() != null
                        ? product.getOneTimePurchaseOfferDetails().getPriceCurrencyCode()
                        : ""
                    )
                    .put("formattedPrice", product.getOneTimePurchaseOfferDetails() != null
                        ? product.getOneTimePurchaseOfferDetails().getFormattedPrice()
                        : ""
                    )
                    .put("formattedPriceWithDiscount",
                        product.getOneTimePurchaseOfferDetails() != null && product.getOneTimePurchaseOfferDetails().getDiscountDisplayInfo() != null
                            ? product.getOneTimePurchaseOfferDetails().getDiscountDisplayInfo().getFormattedPrice()
                            : ""
                    )
                    .put("formattedPriceWithoutDiscount", product.getOneTimePurchaseOfferDetails() != null
                        ? product.getOneTimePurchaseOfferDetails().getFormattedPrice()
                        : ""
                    )
                    .put("discountPercentage",
                        product.getOneTimePurchaseOfferDetails() != null
                            && product.getOneTimePurchaseOfferDetails().getDiscountDisplayInfo() != null
                        ? String.valueOf(product.getOneTimePurchaseOfferDetails().getDiscountDisplayInfo().getPercentageDiscount())
                        : ""
                    )
                    .put("iconUrl", product.getIconUrl());
            } catch (Exception e) {
                logError("Failed to convert a product into JSON object: " + e);
                resultJsonObject = null;
            }

            return Optional.ofNullable(resultJsonObject);
        }

        @NonNull
        public static Optional<JSONObject> productsToJson(@NonNull final List<ProductDetails> products) {
            JSONObject resultJsonObject;

            try {

                final var jsonArray = new JSONArray(products
                    .stream()
                    .map( p -> JsonHelper.productToJson(p).orElse(null) )
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList())
                );

                resultJsonObject = new JSONObject()
                        .put("products", jsonArray);


            } catch (Exception e) {
                logError("Failed to convert a products into JSON object: " + e);
                resultJsonObject = null;
            }

            return Optional.ofNullable(resultJsonObject);
        }

        @NonNull
        private static Optional<JSONObject> purchaseToJson(@NonNull final Purchase purchase) {
            final var products = purchase.getProducts();
            final String productId = products.isEmpty() ? null : products.get(0);

            JSONObject resultJsonObject;

            try {
                resultJsonObject = new JSONObject();

                if (!TextUtils.isEmpty(productId)) {
                    resultJsonObject.put("sku", productId);
                }

                resultJsonObject
                    .put("status",
                        purchase.getPurchaseState() == Purchase.PurchaseState.PURCHASED
                            ? "purchased"
                            : "pending"
                    )
                    .put("orderId", purchase.getOriginalOrderId() != null ? purchase.getOriginalOrderId() : "")
                    // invoiceId and transactionId both map to getOrderId() — the Xsolla mobile SDK
                    // does not expose a separate transaction identifier distinct from the invoice ID.
                    .put("invoiceId", purchase.getOrderId() != null ? purchase.getOrderId() : "")
                    .put("transactionId", purchase.getOrderId() != null ? purchase.getOrderId() : "")
                    .put("developerPayload", purchase.getDeveloperPayload())
                    .put("quantity", purchase.getQuantity())
                    // Zero for purchases restored from the inventory, which records no purchase history.
                    .put("purchaseTimeMillis", purchase.getPurchaseTime())
                    .put("origin", purchase.getOrigin().getWireName())
                    .put("receipt", purchase.getPurchaseToken());
            } catch (Exception e) {
                logError("Failed to convert a purchase into JSON object (" + productId + ")");
                resultJsonObject = null;
            }

            return Optional.ofNullable(resultJsonObject);
        }

        @NonNull
        private static Optional<JSONObject> purchasesToJson(@NonNull final List<Purchase> purchases) {
            JSONObject resultJsonObject;

            try {
                final var jsonArray = new JSONArray(purchases
                    .stream()
                    .map( p -> JsonHelper.purchaseToJson(p).orElse(null) )
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList())
                );
                resultJsonObject = new JSONObject()
                    .put("purchases", jsonArray);

            } catch (Exception e) {
                logError("Failed to convert a purchases into JSON object");
                resultJsonObject = null;
            }

            return Optional.ofNullable(resultJsonObject);
        }

        @NonNull
        private static Optional<JSONObject> consumeToJson(@NonNull final String token) {
            return purchaseTokenToJson(token);
        }

        /**
         * The error JSON of a consume whose outcome is unknown, carrying what C# needs to decide whether it landed.
         * <p>
         * The SKU's quantities are absent when their query failed. Should the JSON fail to build, the result's text is
         * returned behind the native message's opening, which C# takes as an outcome it cannot decide.
         */
        @NonNull
        static String consumeOutcomeUnknownToJson(
            @NonNull final BillingResult result,
            final int quantity,
            @NonNull final Optional<Integer> maybeSkuQuantityBefore,
            @NonNull final Optional<Integer> maybeSkuQuantityAfter,
            final boolean isOtherConsumeOverlapped,
            final boolean isPurchaseOverlapped
        ) {
            try {
                final JSONObject outcome = new JSONObject()
                    .put("quantity", quantity)
                    .put("otherConsumeOverlapped", isOtherConsumeOverlapped)
                    .put("purchaseOverlapped", isPurchaseOverlapped);

                if (maybeSkuQuantityBefore.isPresent()) {
                    outcome.put("skuQuantityBefore", maybeSkuQuantityBefore.get().intValue());
                }

                if (maybeSkuQuantityAfter.isPresent()) {
                    outcome.put("skuQuantityAfter", maybeSkuQuantityAfter.get().intValue());
                }

                return new JSONObject()
                    .put("message", result.getDebugMessage())
                    .put("code", "Internal")
                    .put("consumeOutcomeUnknown", outcome)
                    .toString();
            } catch (JSONException e) {
                logError("Failed to convert an unknown consume outcome into JSON: " + e);

                return "The consume outcome is unknown: " + result;
            }
        }

        @NonNull
        private static Optional<JSONObject> validateToJson(
            @NonNull final NativeValidateResult nativeValidateResult
        ) {
            try {
                return Optional.of(new JSONObject().put("success", true));
//            purchaseTokenToJson(nativeValidateResult.purchaseToken);
            } catch (Exception e) {
                logDebug("[validateToJson] " + e);
                return Optional.empty();
            }
        }

        @NonNull
        private static Optional<JSONObject> tokenToJson(@NonNull final TokenValue tokenValue) {
            JSONObject resultJsonObject;
            try {
                resultJsonObject = new JSONObject()
                    .put("token", tokenValue.toString());
            } catch (Exception e) {
                logDebug("[tokenToJson] " + e);
                resultJsonObject = null;
            }

            return Optional.ofNullable(resultJsonObject);
        }

        @NonNull
        private static Optional<JSONObject> purchaseTokenToJson(@NonNull final String purchaseToken) {
            JSONObject resultJsonObject;
            try {
                resultJsonObject = new JSONObject()
                    .put("purchase_token", purchaseToken);
            } catch (Exception e) {
                logError("Failed to convert a consume into JSON object (" + mask(purchaseToken) + ")");
                resultJsonObject = null;
            }
            return Optional.ofNullable(resultJsonObject);
        }

        public static Optional<LoginXsollaWidget.Args> parseLoginWidgetArgs(
            @NonNull final JSONObject json
        ) {
            return JsonHelper.jsonToConfig(json).flatMap(config_ -> {
                final var integration = config_.getIntegration();

                if (integration instanceof Config.Integration.Xsolla) {
                    final var integration_ = (Config.Integration.Xsolla) integration;

                    final Optional<Pair<LoginUuid, OAuth2ClientId>> maybeLoginUuidWithOAuth2ClientId =
                        integration_.getAuthentication().fold(
                            forOAuth2 -> Optional.of(Pair.create(
                                forOAuth2.getLoginUuid(),
                                forOAuth2.getOAuth2ClientId()
                            )),
                            forJWT -> Optional.empty(),
                            forAutoJWT -> Optional.empty(),
                            forWidget -> Optional.of(Pair.create(
                                forWidget.getLoginUuid(),
                                forWidget.getOAuth2ClientId()
                            )),
                            forSocialWithOAuth2 -> Optional.of(Pair.create(
                                forSocialWithOAuth2.getLoginUuid(),
                                forSocialWithOAuth2.getOAuth2ClientId()
                            )),
                            forSocial -> Optional.empty()
                        );

                    return maybeLoginUuidWithOAuth2ClientId.map(tpl ->
                        new LoginXsollaWidget.Args(tpl.first, tpl.second)
                            .withLocale(config_.getCommon().getLocaleOverride().orElse(null))
                            .withLogSettings(parseLogSettings(json))
                    );
                } else {
                    return Optional.empty();
                }
            });
        }

        private static final class NativeValidateResult {
            @NonNull
            private final String purchaseToken;

            @NonNull
            public String getPurchaseToken() { return purchaseToken; }

            @NonNull
            public static Optional<NativeValidateResult> parse(@Nullable final String purchaseToken) {
                return Optional
                    .ofNullable(purchaseToken)
                    .filter(s -> !TextUtils.isEmpty(s))
                    .map(NativeValidateResult::new);
            }

            private NativeValidateResult(@NonNull final String purchaseToken) {
                this.purchaseToken = purchaseToken;
            }
        }

        /**
         * The reason a password sign-in failed, as the Unity side's {@code XsollaLoginPasswordErrorReason} names it:
         * {@link LoginXsollaPassword}'s errors an app can act on, and {@code Other} for any other error.
         */
        @NonNull
        public static PasswordFailureReason passwordFailureReasonOf(@NonNull final Error error) {
            if (error == LoginXsollaPassword.WRONG_USERNAME_OR_PASSWORD) {
                return PasswordFailureReason.WrongUsernameOrPassword;
            } else if (error == LoginXsollaPassword.ACCOUNT_NOT_CONFIRMED) {
                return PasswordFailureReason.AccountNotConfirmed;
            } else if (error == LoginXsollaPassword.ACCOUNT_BANNED) {
                return PasswordFailureReason.AccountBanned;
            } else if (error == LoginXsollaPassword.CAPTCHA_REQUIRED) {
                return PasswordFailureReason.CaptchaRequired;
            } else if (error == LoginXsollaPassword.AUTHENTICATION_DISABLED) {
                return PasswordFailureReason.AuthenticationDisabled;
            } else {
                return PasswordFailureReason.Other;
            }
        }

        /**
         * Encodes a failed password sign-in for the Unity side, with the error as the message and its reason.
         */
        @NonNull
        public static String passwordErrorToJson(@NonNull final Error error) {
            return createPasswordErrorJson(error.toString(), passwordFailureReasonOf(error));
        }

        /**
         * Encodes a password sign-in failure as the {@code message}/{@code reason} JSON the Unity side parses.
         * <p>
         * The message is free text, so it is escaped; the fallback strips quotes and backslashes so the reason still
         * survives.
         */
        @NonNull
        public static String createPasswordErrorJson(
            @NonNull final String message, @NonNull final PasswordFailureReason reason
        ) {
            try {
                return new JSONObject()
                    .put("message", message)
                    .put("reason", reason.name())
                    .toString();
            } catch (JSONException e) {
                return String.format(Locale.ROOT,
                    "{\"message\":\"%s\",\"reason\":\"%s\"}",
                    message.replace("\"", "").replace("\\", ""), reason.name()
                );
            }
        }

        /**
         * Encodes a failed {@link BillingResult} for the Unity side, mapping its response code to the error code.
         * <p>
         * A null {@code reason} (a failure after the payment UI, which the native SDK doesn't classify) is left out, and
         * the Unity side reports the reason as unknown.
         */
        @NonNull
        public static String billingResultToJson(
            @NonNull final BillingResult billingResult, @Nullable final PurchaseFailureReason reason
        ) {
            final String code;

            switch (billingResult.getResponseCode()) {
                case BillingClient.BillingResponseCode.USER_CANCELED:
                    code = "Cancelled";
                    break;

                case BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE:
                case BillingClient.BillingResponseCode.SERVICE_DISCONNECTED:
                case BillingClient.BillingResponseCode.DEVELOPER_ERROR:
                case BillingClient.BillingResponseCode.BILLING_UNAVAILABLE:
                case BillingClient.BillingResponseCode.ERROR:
                    code = "Internal";
                    break;

                default:
                    code = "Unknown";
                    break;
            }

            return createErrorJson(billingResult.getDebugMessage(), code, reason);
        }

        /**
         * Encodes a purchase failure as the {@code message}/{@code code}/{@code reason} JSON the Unity side parses.
         * <p>
         * The message is free text (native debug messages carry server descriptions, URLs and exception texts), so it is
         * escaped; a single unescaped quote would fail the whole parse and lose the code. The fallback strips quotes and
         * backslashes so the code still survives.
         */
        @NonNull
        public static String createErrorJson(
            @NonNull final String message, @Nullable final String code, @Nullable final PurchaseFailureReason reason
        ) {
            try {
                return new JSONObject()
                    .put("message", message)
                    .put("code", code)
                    .putOpt("reason", reason == null ? null : reason.name())
                    .toString();
            } catch (JSONException e) {
                return String.format(Locale.getDefault(),
                    "{\"message\":\"%s\",\"code\":\"%s\"%s}",
                    message.replace("\"", "").replace("\\", ""), code,
                    reason == null ? "" : ",\"reason\":\"" + reason.name() + "\""
                );
            }
        }

        @Nullable
        public static String paymentEventToJson(@NonNull final PaymentEventType eventType) {
            try {
                return new JSONObject()
                    .put("type", eventType.name())
                    .toString();
            } catch (Exception e) {
                return null;
            }
        }
    }
}
