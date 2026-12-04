package site.futcomp.app;

import android.app.Activity;
import android.app.Application;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.android.billingclient.api.AcknowledgePurchaseParams;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryPurchasesParams;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * FutComp Plus (Google Play Billing): weekly "no ads", "unlimited alerts", the bundle of both,
 * and a one-off season pass (both, until the end of the FC 27 season).
 * The current plan is cached so ads stay off from the first second after launch.
 */
public final class Plus implements com.android.billingclient.api.PurchasesUpdatedListener {

    static final String ADFREE = "futcomp_adfree_weekly";
    static final String ALERTS = "futcomp_alerts_weekly";
    static final String BUNDLE = "futcomp_plus_weekly";
    static final String SEASON = "futcomp_season_fc27";
    static final List<String> SUBS = Arrays.asList(BUNDLE, ADFREE, ALERTS);
    /** The season pass ends when FC 28 takes over (UTC). */
    static final long SEASON_END = utc(2027, Calendar.OCTOBER, 1);
    static final String SEASON_UNTIL = "30 Sep 2027";

    interface Done { void done(@Nullable String error, boolean cancelled); }
    interface PlanListener { void planChanged(String plan); }

    private static Plus instance;
    private final Application app;
    private final SharedPreferences prefs;
    private final BillingClient billing;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, ProductDetails> products = new HashMap<>();
    private final List<PlanListener> listeners = new ArrayList<>();
    private final List<Runnable> whenConnected = new ArrayList<>();
    private boolean connecting;
    private @Nullable Done pendingBuy;

    static void init(Application app) { if (instance == null) instance = new Plus(app); }
    static Plus get() { return instance; }

    private Plus(Application app) {
        this.app = app;
        prefs = app.getSharedPreferences("plus", Application.MODE_PRIVATE);
        billing = BillingClient.newBuilder(app)
                .setListener(this)
                .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
                .enableAutoServiceReconnection()
                .build();
        connect(this::refreshAll);
    }

    // ------------------------------------------------------------------ state

    /** free · adfree · alerts · bundle · season */
    String plan() { return prefs.getString("plan", "free"); }

    boolean adFree() {
        String p = plan();
        return p.equals("adfree") || p.equals("bundle") || p.equals("season");
    }

    /** A random id for price alerts (no account needed); kept for the life of the install. */
    String deviceId() {
        String id = prefs.getString("device", null);
        if (id == null) {
            byte[] b = new byte[16];
            new SecureRandom().nextBytes(b);
            StringBuilder s = new StringBuilder();
            for (byte x : b) s.append(String.format("%02x", x));
            id = s.toString();
            prefs.edit().putString("device", id).apply();
        }
        return id;
    }

    void addListener(PlanListener l) { listeners.add(l); }
    void removeListener(PlanListener l) { listeners.remove(l); }

    /** Store prices for the products that are set up in Play Console (formatted, e.g. "£0.99"). */
    Map<String, String> prices() {
        Map<String, String> out = new HashMap<>();
        for (Map.Entry<String, ProductDetails> e : products.entrySet()) {
            ProductDetails d = e.getValue();
            if (d.getSubscriptionOfferDetails() != null && !d.getSubscriptionOfferDetails().isEmpty()) {
                List<ProductDetails.PricingPhase> phases = baseOffer(d).getPricingPhases().getPricingPhaseList();
                out.put(e.getKey(), phases.get(phases.size() - 1).getFormattedPrice());   // the price after any intro offer
            } else if (d.getOneTimePurchaseOfferDetails() != null) {
                out.put(e.getKey(), d.getOneTimePurchaseOfferDetails().getFormattedPrice());
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ billing

    private void connect(Runnable then) {
        if (billing.isReady()) { then.run(); return; }
        whenConnected.add(then);
        if (connecting) return;
        connecting = true;
        billing.startConnection(new BillingClientStateListener() {
            @Override public void onBillingSetupFinished(@NonNull BillingResult r) {
                main.post(() -> {
                    connecting = false;
                    List<Runnable> run = new ArrayList<>(whenConnected);
                    whenConnected.clear();
                    if (r.getResponseCode() == BillingClient.BillingResponseCode.OK) for (Runnable x : run) x.run();
                    else if (pendingBuy != null) { pendingBuy.done("store unavailable", false); pendingBuy = null; }
                });
            }
            @Override public void onBillingServiceDisconnected() { main.post(() -> connecting = false); }
        });
    }

    private void refreshAll() {
        queryProducts(null);
        refreshPurchases(null);
    }

    private void queryProducts(@Nullable Runnable then) {
        List<QueryProductDetailsParams.Product> subs = new ArrayList<>();
        for (String id : SUBS) subs.add(QueryProductDetailsParams.Product.newBuilder()
                .setProductId(id).setProductType(BillingClient.ProductType.SUBS).build());
        billing.queryProductDetailsAsync(QueryProductDetailsParams.newBuilder().setProductList(subs).build(), (r, result) -> {
            List<ProductDetails> list = result.getProductDetailsList();
            main.post(() -> { for (ProductDetails d : list) products.put(d.getProductId(), d); });
            List<QueryProductDetailsParams.Product> once = Collections.singletonList(QueryProductDetailsParams.Product.newBuilder()
                    .setProductId(SEASON).setProductType(BillingClient.ProductType.INAPP).build());
            billing.queryProductDetailsAsync(QueryProductDetailsParams.newBuilder().setProductList(once).build(), (r2, result2) -> {
                List<ProductDetails> list2 = result2.getProductDetailsList();
                main.post(() -> {
                    for (ProductDetails d : list2) products.put(d.getProductId(), d);
                    if (then != null) then.run();
                });
            });
        });
    }

    /** Re-reads what this Google account owns and works out the plan. */
    void refreshPurchases(@Nullable Runnable then) {
        connect(() -> {
            Set<String> owned = new HashSet<>();
            billing.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build(), (r, subs) -> {
                billing.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.INAPP).build(), (r2, inapp) -> {
                    boolean bothOk = r.getResponseCode() == BillingClient.BillingResponseCode.OK
                            && r2.getResponseCode() == BillingClient.BillingResponseCode.OK;
                    List<Purchase> all = new ArrayList<>(subs);
                    all.addAll(inapp);
                    for (Purchase p : all) {
                        if (p.getPurchaseState() != Purchase.PurchaseState.PURCHASED) continue;
                        acknowledge(p);
                        owned.addAll(p.getProducts());
                    }
                    main.post(() -> {
                        if (bothOk) setPlan(planFor(owned));   // offline / store error: keep the cached plan
                        if (then != null) then.run();
                    });
                });
            });
        });
    }

    static String planFor(Set<String> owned) {
        if (owned.contains(SEASON) && System.currentTimeMillis() < SEASON_END) return "season";
        if (owned.contains(BUNDLE) || (owned.contains(ADFREE) && owned.contains(ALERTS))) return "bundle";
        if (owned.contains(ADFREE)) return "adfree";
        if (owned.contains(ALERTS)) return "alerts";
        return "free";
    }

    private void setPlan(String plan) {
        if (plan.equals(plan())) return;
        prefs.edit().putString("plan", plan).apply();
        for (PlanListener l : new ArrayList<>(listeners)) l.planChanged(plan);
    }

    private void acknowledge(Purchase p) {
        if (p.isAcknowledged()) return;
        billing.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(p.getPurchaseToken()).build(), r -> { });
    }

    private static ProductDetails.SubscriptionOfferDetails baseOffer(ProductDetails d) {
        List<ProductDetails.SubscriptionOfferDetails> offers = d.getSubscriptionOfferDetails();
        for (ProductDetails.SubscriptionOfferDetails o : offers) if (o.getOfferId() == null) return o;   // the base plan
        return offers.get(0);
    }

    void buy(Activity activity, String productId, Done done) {
        connect(() -> {
            ProductDetails d = products.get(productId);
            if (d == null) {                        // products not loaded yet (first launch, slow network): try once more
                queryProducts(() -> {
                    ProductDetails again = products.get(productId);
                    if (again == null) done.done("not available", false); else launch(activity, again, done);
                });
                return;
            }
            launch(activity, d, done);
        });
    }

    private void launch(Activity activity, ProductDetails d, Done done) {
        BillingFlowParams.ProductDetailsParams.Builder item = BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(d);
        if (d.getSubscriptionOfferDetails() != null && !d.getSubscriptionOfferDetails().isEmpty()) {
            item.setOfferToken(baseOffer(d).getOfferToken());
        }
        pendingBuy = done;
        BillingResult r = billing.launchBillingFlow(activity, BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(Collections.singletonList(item.build())).build());
        if (r.getResponseCode() != BillingClient.BillingResponseCode.OK) {
            pendingBuy = null;
            done.done(r.getResponseCode() == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED ? null : "store error " + r.getResponseCode(), false);
            if (r.getResponseCode() == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED) refreshPurchases(null);
        }
    }

    @Override
    public void onPurchasesUpdated(@NonNull BillingResult r, @Nullable List<Purchase> purchases) {
        main.post(() -> {
            Done done = pendingBuy;
            pendingBuy = null;
            int code = r.getResponseCode();
            if (code == BillingClient.BillingResponseCode.OK && purchases != null) {
                boolean pending = false;
                for (Purchase p : purchases) if (p.getPurchaseState() == Purchase.PurchaseState.PENDING) pending = true;
                final String result = pending ? "payment pending" : null;
                refreshPurchases(() -> { if (done != null) done.done(result, false); });
            } else if (done != null) {
                done.done(code == BillingClient.BillingResponseCode.USER_CANCELED ? null : "store error " + code,
                        code == BillingClient.BillingResponseCode.USER_CANCELED);
            }
        });
    }

    private static long utc(int y, int m, int d) {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        c.clear();
        c.set(y, m, d);
        return c.getTimeInMillis();
    }
}
