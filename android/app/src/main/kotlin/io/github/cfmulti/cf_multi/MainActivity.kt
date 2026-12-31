package io.github.cfmulti.cf_multi

import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity() {
    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger
        CfNativePlugin(this).register(messenger)
        CfWebViewPlugin.register(this, messenger, flutterEngine.platformViewsController.registry)
    }
}
