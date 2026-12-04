package site.futcomp.app;

import android.app.Application;

public class FutCompApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        Plus.init(this);          // first: Ads asks it whether ads are on
        Ads.init(this);
        PushService.createChannel(this);
    }
}
