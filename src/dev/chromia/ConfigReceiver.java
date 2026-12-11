package dev.chromia;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Chrome 进程启动后会来这里要配置：收到请求就把本机 prefs 整包推回去。 */
public class ConfigReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ConfigPusher.ACTION_REQUEST.equals(intent.getAction())) return;
        ConfigPusher.pushFromStore(context.getApplicationContext());
    }
}
