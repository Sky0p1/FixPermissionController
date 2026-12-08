package com.example.module;

import android.annotation.SuppressLint;
import android.app.AppOpsManager;
import android.app.Application;
import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;

import androidx.annotation.NonNull;

import java.lang.reflect.Method;
import java.util.Collections;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

@SuppressLint({"PrivateApi", "BlockedPrivateApi"})
public class MainModule extends XposedModule {

    private static final String TAG = "FixPermController";

    @Override
    public void onPackageReady(@NonNull PackageReadyParam param) {
        if (!"com.google.android.permissioncontroller".equals(param.getPackageName())) {
            return;
        }

        ClassLoader classLoader = param.getClassLoader();

        // Fix 1: Bridge 4-arg checkOpRawNoThrow (Android 16) -> 3-arg unsafeCheckOpRawNoThrow (Android 15)
        try {
            Class<?> appOpsCompat = classLoader.loadClass(
                    "com.android.permissioncontroller.permission.compat.AppOpsManagerCompat"
            );
            Method checkOpMethod = appOpsCompat.getDeclaredMethod(
                    "checkOpRawNoThrow",
                    String.class, int.class, String.class, String.class
            );
            hook(checkOpMethod).intercept(new CheckOpHooker());
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to hook checkOpRawNoThrow", t);
        }

        // Fix 2: Catch NameNotFoundException (e.g. android.permission.RANGING) in PermissionMapping
        try {
            Class<?> permMapping = classLoader.loadClass(
                    "com.android.permissioncontroller.permission.utils.PermissionMapping"
            );
            for (Method m : permMapping.getDeclaredMethods()) {
                if ("getPlatformPermissionsOfGroup".equals(m.getName())) {
                    hook(m).intercept(new PermissionMappingHooker());
                }
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to hook PermissionMapping", t);
        }
    }

    private static Context getCurrentContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Application app = (Application) at.getMethod("currentApplication").invoke(null);
            return app != null ? app.getApplicationContext() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static class CheckOpHooker implements XposedInterface.Hooker {
        @Override
        public Object intercept(@NonNull XposedInterface.Chain chain) throws Throwable {
            Object[] args = chain.getArgs().toArray();
            String op = (String) args[0];
            int uid = (int) args[1];
            String pkg = (String) args[2];

            Context ctx = getCurrentContext();
            if (ctx != null) {
                AppOpsManager appOps = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
                if (appOps != null) {
                    return appOps.unsafeCheckOpRawNoThrow(op, uid, pkg);
                }
            }
            return AppOpsManager.MODE_ALLOWED;
        }
    }

    private static class PermissionMappingHooker implements XposedInterface.Hooker {
        @Override
        public Object intercept(@NonNull XposedInterface.Chain chain) throws Throwable {
            try {
                return chain.proceed();
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                if (cause instanceof PackageManager.NameNotFoundException || t instanceof PackageManager.NameNotFoundException) {
                    return Collections.emptyList();
                }
                throw t;
            }
        }
    }
}
