package site.futcomp.app;

import android.app.Application;

public class FutCompApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        Ads.init(this);
    }
}
