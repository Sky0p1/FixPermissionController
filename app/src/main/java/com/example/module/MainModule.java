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
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

@SuppressLint({"PrivateApi", "BlockedPrivateApi"})
public class MainModule extends XposedModule {

    private static final String TAG = "FixPermController";
    private final AtomicBoolean hooked = new AtomicBoolean(false);

    @Override
    public void onPackageReady(@NonNull PackageReadyParam param) {
        if (!"com.google.android.permissioncontroller".equals(param.getPackageName())) {
            return;
        }

        // Try immediately in case real ClassLoader is already populated
        tryInstallHooks(param.getClassLoader());

        // Also hook Application.attach(Context) so we catch the real PathClassLoader after resources-only ClassLoader
        if (!hooked.get()) {
            try {
                Method attach = Application.class.getDeclaredMethod("attach", Context.class);
                hook(attach).intercept(chain -> {
                    Object res = chain.proceed();
                    try {
                        Context ctx = (Context) chain.getArgs().get(0);
                        if (ctx != null) {
                            tryInstallHooks(ctx.getClassLoader());
                        }
                    } catch (Throwable t) {
                        Log.e(TAG, "Error in Application.attach hook", t);
                    }
                    return res;
                });
            } catch (Throwable t) {
                Log.e(TAG, "Failed to hook Application.attach", t);
            }
        }
    }

    private void tryInstallHooks(ClassLoader classLoader) {
        if (classLoader == null || hooked.get()) {
            return;
        }

        try {
            Class<?> appOpsCompat = classLoader.loadClass(
                    "com.android.permissioncontroller.permission.compat.AppOpsManagerCompat"
            );
            // If we reached here, this is the REAL ClassLoader!
            if (!hooked.compareAndSet(false, true)) {
                return;
            }

            for (Method m : appOpsCompat.getDeclaredMethods()) {
                if ("checkOpRawNoThrow".equals(m.getName())) {
                    hook(m).intercept(new CheckOpHooker());
                    Log.i(TAG, "Hooked checkOpRawNoThrow: " + m);
                }
            }

            Class<?> permMapping = classLoader.loadClass(
                    "com.android.permissioncontroller.permission.utils.PermissionMapping"
            );
            for (Method m : permMapping.getDeclaredMethods()) {
                if ("getPlatformPermissionsOfGroup".equals(m.getName())) {
                    hook(m).intercept(new PermissionMappingHooker(m.getReturnType()));
                    Log.i(TAG, "Hooked getPlatformPermissionsOfGroup: " + m);
                }
            }
        } catch (ClassNotFoundException ignored) {
            // Resources-only ClassLoader with empty DexPathList; wait for Application.attach
        } catch (Throwable t) {
            Log.e(TAG, "Hook installation error", t);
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
            Context ctx = null;
            String op = null;
            int uid = -1;
            String pkg = null;

            for (Object arg : args) {
                if (arg instanceof Context && ctx == null) {
                    ctx = (Context) arg;
                } else if (arg instanceof Integer && uid == -1) {
                    uid = (Integer) arg;
                } else if (arg instanceof String) {
                    if (op == null) {
                        op = (String) arg;
                    } else if (pkg == null) {
                        pkg = (String) arg;
                    }
                }
            }

            if (ctx == null) {
                ctx = getCurrentContext();
            }

            if (ctx != null && op != null && pkg != null) {
                AppOpsManager appOps = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
                if (appOps != null) {
                    return appOps.unsafeCheckOpRawNoThrow(op, uid, pkg);
                }
            }
            return AppOpsManager.MODE_ALLOWED;
        }
    }

    private static class PermissionMappingHooker implements XposedInterface.Hooker {
        private final Class<?> returnType;

        PermissionMappingHooker(Class<?> returnType) {
            this.returnType = returnType;
        }

        @Override
        public Object intercept(@NonNull XposedInterface.Chain chain) throws Throwable {
            try {
                return chain.proceed();
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                if (cause instanceof PackageManager.NameNotFoundException || t instanceof PackageManager.NameNotFoundException) {
                    if (Set.class.isAssignableFrom(returnType)) {
                        return Collections.emptySet();
                    }
                    if (List.class.isAssignableFrom(returnType)) {
                        return Collections.emptyList();
                    }
                    return Collections.emptySet();
                }
                throw t;
            }
        }
    }
}
