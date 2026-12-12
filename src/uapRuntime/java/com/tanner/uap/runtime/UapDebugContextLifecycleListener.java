package com.tanner.uap.runtime;

import org.apache.catalina.Context;
import org.apache.catalina.Lifecycle;
import org.apache.catalina.LifecycleEvent;
import org.apache.catalina.LifecycleListener;
import org.apache.catalina.Loader;
import org.apache.catalina.loader.WebappLoader;

import java.lang.reflect.Method;
import java.util.Set;

/**
 * Context lifecycle listener injected via {@link DelegatingContextConfigSource} into
 * {@code conf/context.xml}. On {@link Lifecycle#BEFORE_START_EVENT}, enables parent-first
 * classloading and {@link DedupParallelWebappClassLoader} strictly for the configured
 * debug target webapps, leaving all other hotwebs contexts completely untouched.
 */
public class UapDebugContextLifecycleListener implements LifecycleListener {

    private static final String DEFAULT_PARALLEL_LOADER =
            "org.apache.catalina.loader.ParallelWebappClassLoader";
    private static final String DEFAULT_WEBAPP_LOADER =
            "org.apache.catalina.loader.WebappClassLoader";

    private final Set<String> delegateApps;

    public UapDebugContextLifecycleListener() {
        this(UapRuntimeConstants.parseAppList(System.getProperty(UapRuntimeConstants.PROP_DELEGATE_APPS)));
    }

    public UapDebugContextLifecycleListener(Set<String> delegateApps) {
        this.delegateApps = delegateApps;
    }

    @Override
    public void lifecycleEvent(LifecycleEvent event) {
        if (event == null || !Lifecycle.BEFORE_START_EVENT.equals(event.getType())) {
            return;
        }
        Lifecycle lifecycle = event.getLifecycle();
        if (!(lifecycle instanceof Context)) {
            return;
        }
        Context context = (Context) lifecycle;
        String appName = UapRuntimeConstants.normalizeAppName(context.getPath());
        if (appName.isEmpty() || !delegateApps.contains(appName)) {
            if (UapRuntimeConstants.isVerbose()) {
                System.out.println("[YonDevTools] Keeping default child-first classloader for context '"
                        + context.getPath() + "'");
            }
            return;
        }

        enableContextDelegateIfSupported(context);
        configureDedupLoader(context, appName);
    }

    private void enableContextDelegateIfSupported(Context context) {
        try {
            Method setDelegate = context.getClass().getMethod("setDelegate", boolean.class);
            setDelegate.invoke(context, Boolean.TRUE);
        } catch (Exception ignored) {
            // StandardContext exposes setDelegate(boolean); ignore if a custom Context does not.
        }
    }

    private void configureDedupLoader(Context context, String appName) {
        String dedupLoaderClass = DedupParallelWebappClassLoader.class.getName();
        Loader existing = context.getLoader();
        if (existing == null) {
            WebappLoader loader = new WebappLoader(context.getParentClassLoader());
            loader.setDelegate(true);
            loader.setLoaderClass(dedupLoaderClass);
            context.setLoader(loader);
            System.out.println("[YonDevTools] Zero-mutation parent-first + dedup classloader enabled for context '/"
                    + appName + "' (docBase=" + context.getDocBase() + ")");
            return;
        }
        existing.setDelegate(true);
        if (existing instanceof WebappLoader) {
            WebappLoader webappLoader = (WebappLoader) existing;
            String currentClass = webappLoader.getLoaderClass();
            if (currentClass == null
                    || currentClass.trim().isEmpty()
                    || DEFAULT_PARALLEL_LOADER.equals(currentClass)
                    || DEFAULT_WEBAPP_LOADER.equals(currentClass)
                    || dedupLoaderClass.equals(currentClass)) {
                webappLoader.setLoaderClass(dedupLoaderClass);
                System.out.println("[YonDevTools] Zero-mutation parent-first + dedup classloader configured on existing WebappLoader for context '/"
                        + appName + "'");
            } else {
                System.out.println("[YonDevTools] Enabled parent-first delegation on custom WebappLoader ("
                        + currentClass + ") for context '/" + appName + "'");
            }
        } else {
            System.out.println("[YonDevTools] Enabled parent-first delegation on custom Loader ("
                    + existing.getClass().getName() + ") for context '/" + appName + "'");
        }
    }
}
