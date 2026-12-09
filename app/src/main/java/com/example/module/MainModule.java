package com.example.module;

import android.annotation.SuppressLint;
import android.app.AppOpsManager;
import android.app.Application;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.util.Log;

import androidx.annotation.NonNull;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import dalvik.system.BaseDexClassLoader;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

@SuppressLint({"PrivateApi", "BlockedPrivateApi"})
public class MainModule extends XposedModule {

    private static final String TAG = "FixPermController";
    private final AtomicBoolean hookedAppOps = new AtomicBoolean(false);
    private final AtomicBoolean hookedMapping = new AtomicBoolean(false);
    private static final ThreadLocal<Boolean> IN_HOOK = ThreadLocal.withInitial(() -> false);

    @Override
    public void onPackageLoaded(@NonNull PackageLoadedParam param) {
        if (!"com.google.android.permissioncontroller".equals(param.getPackageName())) {
            return;
        }
        log(Log.INFO, TAG, "onPackageLoaded fired for PermissionController");

        // 1. Hook ApplicationPackageManager.getPermissionInfo directly (framework class - always available!)
        try {
            Class<?> appPm = Class.forName("android.app.ApplicationPackageManager");
            Method getPermInfo = appPm.getDeclaredMethod("getPermissionInfo", String.class, int.class);
            hook(getPermInfo).intercept(chain -> {
                try {
                    return chain.proceed();
                } catch (Throwable t) {
                    Throwable cause = t.getCause() != null ? t.getCause() : t;
                    if (cause instanceof PackageManager.NameNotFoundException || t instanceof PackageManager.NameNotFoundException) {
                        String permName = (String) chain.getArgs().get(0);
                        log(Log.WARN, TAG, "Bypassed missing Android 16 permission: " + permName);
                        PermissionInfo info = new PermissionInfo();
                        info.name = permName;
                        info.packageName = "android";
                        info.protectionLevel = PermissionInfo.PROTECTION_NORMAL;
                        return info;
                    }
                    throw t;
                }
            });
            log(Log.INFO, TAG, "SUCCESS hooked ApplicationPackageManager.getPermissionInfo");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to hook getPermissionInfo", t);
        }

        // 2. Hook BaseDexClassLoader.findClass to catch AppOpsManagerCompat & PermissionMapping as each loads
        try {
            Method findClass = BaseDexClassLoader.class.getDeclaredMethod("findClass", String.class);
            hook(findClass).intercept(chain -> {
                Object result = chain.proceed();
                if (!Boolean.TRUE.equals(IN_HOOK.get()) && result instanceof Class<?>) {
                    Class<?> cls = (Class<?>) result;
                    String name = cls.getName();
                    if ("com.android.permissioncontroller.permission.compat.AppOpsManagerCompat".equals(name)
                            || "com.android.permissioncontroller.permission.utils.PermissionMapping".equals(name)) {
                        IN_HOOK.set(true);
                        try {
                            tryInstallHooks(cls.getClassLoader());
                        } finally {
                            IN_HOOK.set(false);
                        }
                    }
                }
                return result;
            });
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to hook BaseDexClassLoader.findClass", t);
        }
    }

    @Override
    public void onPackageReady(@NonNull PackageReadyParam param) {
        if (!"com.google.android.permissioncontroller".equals(param.getPackageName())) {
            return;
        }
        if (!Boolean.TRUE.equals(IN_HOOK.get())) {
            IN_HOOK.set(true);
            try {
                tryInstallHooks(param.getClassLoader());
            } finally {
                IN_HOOK.set(false);
            }
        }
    }

    private void tryInstallHooks(ClassLoader classLoader) {
        if (classLoader == null) {
            return;
        }

        if (!hookedAppOps.get()) {
            try {
                Class<?> appOpsCompat = classLoader.loadClass(
                        "com.android.permissioncontroller.permission.compat.AppOpsManagerCompat"
                );
                if (hookedAppOps.compareAndSet(false, true)) {
                    for (Method m : appOpsCompat.getDeclaredMethods()) {
                        if ("checkOpRawNoThrow".equals(m.getName())) {
                            hook(m).intercept(new CheckOpHooker());
                            log(Log.INFO, TAG, "SUCCESS hooked checkOpRawNoThrow: " + m);
                        }
                    }
                }
            } catch (ClassNotFoundException ignored) {
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "AppOps hook error", t);
            }
        }

        if (!hookedMapping.get()) {
            try {
                Class<?> permMapping = classLoader.loadClass(
                        "com.android.permissioncontroller.permission.utils.PermissionMapping"
                );
                if (hookedMapping.compareAndSet(false, true)) {
                    for (Method m : permMapping.getDeclaredMethods()) {
                        if ("getPlatformPermissionsOfGroup".equals(m.getName())) {
                            hook(m).intercept(new PermissionMappingHooker(m.getReturnType()));
                            log(Log.INFO, TAG, "SUCCESS hooked getPlatformPermissionsOfGroup: " + m);
                        }
                    }
                }
            } catch (ClassNotFoundException ignored) {
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "PermissionMapping hook error", t);
            }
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
