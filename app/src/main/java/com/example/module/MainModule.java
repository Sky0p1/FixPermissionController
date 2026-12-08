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

        // Fix 1: Hook ALL overloads of AppOpsManagerCompat.checkOpRawNoThrow
        try {
            Class<?> appOpsCompat = classLoader.loadClass(
                    "com.android.permissioncontroller.permission.compat.AppOpsManagerCompat"
            );
            for (Method m : appOpsCompat.getDeclaredMethods()) {
                if ("checkOpRawNoThrow".equals(m.getName())) {
                    hook(m).intercept(new CheckOpHooker());
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook checkOpRawNoThrow", t);
        }

        // Fix 2: Catch NameNotFoundException in PermissionMapping
        try {
            Class<?> permMapping = classLoader.loadClass(
                    "com.android.permissioncontroller.permission.utils.PermissionMapping"
            );
            for (Method m : permMapping.getDeclaredMethods()) {
                if ("getPlatformPermissionsOfGroup".equals(m.getName())) {
                    hook(m).intercept(new PermissionMappingHooker(m.getReturnType()));
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook PermissionMapping", t);
        }

        // Diagnostic: Log any exception thrown inside AppPermGroupUiInfoLiveData
        try {
            Class<?> uiInfoLiveData = classLoader.loadClass(
                    "com.android.permissioncontroller.permission.data.AppPermGroupUiInfoLiveData"
            );
            for (Method m : uiInfoLiveData.getDeclaredMethods()) {
                if ("getAppPermGroupUiInfo".equals(m.getName())) {
                    hook(m).intercept(new DiagnosticHooker());
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook AppPermGroupUiInfoLiveData", t);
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

    private static class DiagnosticHooker implements XposedInterface.Hooker {
        @Override
        public Object intercept(@NonNull XposedInterface.Chain chain) throws Throwable {
            try {
                return chain.proceed();
            } catch (Throwable t) {
                Log.e(TAG, "Inner LiveData failure", t);
                return null;
            }
        }
    }
}
