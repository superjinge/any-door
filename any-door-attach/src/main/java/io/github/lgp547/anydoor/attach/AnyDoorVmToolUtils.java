/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
 
package io.github.lgp547.anydoor.attach;

import arthas.VmTool;
import com.taobao.arthas.common.OSUtils;
import io.github.lgp547.anydoor.common.util.AnyDoorBeanUtil;
import io.github.lgp547.anydoor.common.util.AnyDoorFileUtil;

import java.io.File;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class AnyDoorVmToolUtils {
    
    private static VmTool instance = null;
    
    public static void init() {
        if (instance != null) {
            return;
        }
        
        String libName;
        if (OSUtils.isMac()) {
            libName = "libArthasJniLibrary.dylib";
        } else if (OSUtils.isLinux()) {
            libName = "libArthasJniLibrary-x64.so";
        } else if (OSUtils.isWindows()) {
            libName = "libArthasJniLibrary-x64.dll";
        } else {
            throw new IllegalStateException("unsupported os");
        }
        
        CodeSource codeSource = AnyDoorVmToolUtils.class.getProtectionDomain().getCodeSource();
        String libPath = null;
        if (codeSource != null) {
            try {
                File bootJarPath = new File(codeSource.getLocation().toURI().getSchemeSpecificPart());
                
                libPath = AnyDoorFileUtil.copyChildFile(bootJarPath, "vmlib/" + libName);
                instance = VmTool.getInstance(libPath);
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
        }
        
        if (instance == null) {
            throw new IllegalStateException("VmToolUtils init fail. codeSource: " + codeSource + " libPath: " + libPath);
        }
    }
    
    public static <T> T getOrGenInstance(Class<T> klass) {
        T[] instances = instance.getInstances(klass);
        if (instances.length == 0) {
            return AnyDoorBeanUtil.instantiate(klass);
        } else {
            return instances[0];
        }
    }
    
    public static <T> T[] getInstances(Class<T> klass) {
        return instance.getInstances(klass);
    }
    
    public static Object getInstance(Class<?> clazz, boolean isGetTargetObject) {
        Object instanceObj = getInstance(clazz);
        if (isGetTargetObject) {
            return unwrapAopProxy(instanceObj, clazz.getClassLoader());
        } else {
            return instanceObj;
        }
    }
    
    /**
     * 优先通过spring 上下文获取（兼容 Tomcat WebappClassLoader 与 Spring Boot AppClassLoader）
     */
    public static Object getInstance(Class<?> clazz) {
        try {
            Object springBean = getSpringBean(clazz);
            if (springBean != null) {
                return springBean;
            }
        } catch (Throwable ignored) {
        }
        Object[] instances = AnyDoorVmToolUtils.getInstances(clazz);
        if (instances.length == 0) {
            return AnyDoorBeanUtil.instantiate(clazz);
        } else {
            return instances[0];
        }
    }

    private static Object getSpringBean(Class<?> clazz) {
        ClassLoader targetClassLoader = clazz.getClassLoader();
        if (targetClassLoader == null) {
            targetClassLoader = AnyDoorVmToolUtils.class.getClassLoader();
        }
        Class<?> appCtxClass = loadClassSilently(targetClassLoader, "org.springframework.context.ApplicationContext");
        if (appCtxClass == null && targetClassLoader != AnyDoorVmToolUtils.class.getClassLoader()) {
            appCtxClass = loadClassSilently(AnyDoorVmToolUtils.class.getClassLoader(), "org.springframework.context.ApplicationContext");
        }

        if (appCtxClass != null) {
            Object[] appContexts = instance.getInstances(appCtxClass);
            if (appContexts != null && appContexts.length > 0) {
                List<Object> sortedContexts = sortApplicationContexts(appContexts, appCtxClass, targetClassLoader);
                initContextClassLoaders(sortedContexts, appCtxClass, targetClassLoader);
                try {
                    Method getBeanMethod = appCtxClass.getMethod("getBean", Class.class);
                    for (Object appCtx : sortedContexts) {
                        try {
                            Object bean = getBeanMethod.invoke(appCtx, clazz);
                            if (bean != null) {
                                return bean;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        Class<?> beanFactoryClass = loadClassSilently(targetClassLoader, "org.springframework.beans.factory.BeanFactory");
        if (beanFactoryClass == null && targetClassLoader != AnyDoorVmToolUtils.class.getClassLoader()) {
            beanFactoryClass = loadClassSilently(AnyDoorVmToolUtils.class.getClassLoader(), "org.springframework.beans.factory.BeanFactory");
        }
        if (beanFactoryClass != null) {
            Object[] beanFactories = instance.getInstances(beanFactoryClass);
            if (beanFactories != null && beanFactories.length > 0) {
                try {
                    Method getBeanMethod = beanFactoryClass.getMethod("getBean", Class.class);
                    for (Object beanFactory : beanFactories) {
                        try {
                            Object bean = getBeanMethod.invoke(beanFactory, clazz);
                            if (bean != null) {
                                return bean;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static List<Object> sortApplicationContexts(Object[] appContexts, Class<?> appCtxClass, ClassLoader targetClassLoader) {
        List<Object> contextList = new ArrayList<>(Arrays.asList(appContexts));
        if (contextList.size() <= 1) {
            return contextList;
        }
        String contextName = System.getProperty("anydoor.spring.core.context.name");
        Method getDisplayNameMethod = null;
        Method getClassLoaderMethod = null;
        try {
            getDisplayNameMethod = appCtxClass.getMethod("getDisplayName");
        } catch (Throwable ignored) {
        }
        try {
            getClassLoaderMethod = appCtxClass.getMethod("getClassLoader");
        } catch (Throwable ignored) {
        }

        if (contextName != null && !contextName.isEmpty() && getDisplayNameMethod != null) {
            List<Object> matched = new ArrayList<>();
            for (Object ctx : contextList) {
                String displayName = invokeStringMethod(getDisplayNameMethod, ctx);
                if (displayName.contains(contextName)) {
                    matched.add(ctx);
                }
            }
            if (!matched.isEmpty()) {
                return matched;
            }
            throw new IllegalArgumentException("not found context name: " + contextName);
        }

        List<String> priorityNames = Arrays.asList(
                "WebServerApplicationContext",
                "ReactiveWebApplicationContext",
                "WebApplicationContext",
                "ConfigurableApplicationContext"
        );
        final Method displayNameMethod = getDisplayNameMethod;
        final Method classLoaderMethod = getClassLoaderMethod;
        contextList.sort((ctx1, ctx2) -> {
            if (classLoaderMethod != null && targetClassLoader != null) {
                boolean match1 = targetClassLoader == invokeObjectMethod(classLoaderMethod, ctx1);
                boolean match2 = targetClassLoader == invokeObjectMethod(classLoaderMethod, ctx2);
                if (match1 != match2) {
                    return match1 ? -1 : 1;
                }
            }
            String name1 = invokeStringMethod(displayNameMethod, ctx1);
            String name2 = invokeStringMethod(displayNameMethod, ctx2);
            for (String s : priorityNames) {
                boolean c1 = name1.contains(s);
                boolean c2 = name2.contains(s);
                if (c1 != c2) {
                    return c1 ? -1 : 1;
                }
            }
            return 0;
        });
        return contextList;
    }

    private static void initContextClassLoaders(List<Object> contexts, Class<?> appCtxClass, ClassLoader fallbackLoader) {
        Class<?> defaultResourceLoaderClass = loadClassSilently(fallbackLoader, "org.springframework.core.io.DefaultResourceLoader");
        if (defaultResourceLoaderClass == null) {
            return;
        }
        try {
            Method getClassLoader = appCtxClass.getMethod("getClassLoader");
            Method setClassLoader = defaultResourceLoaderClass.getMethod("setClassLoader", ClassLoader.class);
            for (Object ctx : contexts) {
                if (defaultResourceLoaderClass.isInstance(ctx)) {
                    Object cl = getClassLoader.invoke(ctx);
                    if (cl instanceof ClassLoader) {
                        setClassLoader.invoke(ctx, cl);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Object unwrapAopProxy(Object candidate, ClassLoader fallbackLoader) {
        if (candidate == null) {
            return null;
        }
        ClassLoader cl = candidate.getClass().getClassLoader();
        if (cl == null) {
            cl = fallbackLoader;
        }
        Class<?> springProxyClass = loadClassSilently(cl, "org.springframework.aop.SpringProxy");
        Class<?> advisedClass = loadClassSilently(cl, "org.springframework.aop.framework.Advised");
        if (springProxyClass == null || advisedClass == null) {
            return candidate;
        }
        Object current = candidate;
        try {
            Method getTargetSourceMethod = advisedClass.getMethod("getTargetSource");
            while (current != null
                    && springProxyClass.isInstance(current)
                    && (Proxy.isProxyClass(current.getClass()) || current.getClass().getName().contains("$$"))
                    && advisedClass.isInstance(current)) {
                Object targetSource = getTargetSourceMethod.invoke(current);
                if (targetSource == null) {
                    break;
                }
                Object target = targetSource.getClass().getMethod("getTarget").invoke(targetSource);
                if (target == null || target == current) {
                    break;
                }
                current = target;
            }
        } catch (Throwable ex) {
            System.err.println("Failed to unwrap proxied object");
            ex.printStackTrace();
        }
        return current;
    }

    private static Class<?> loadClassSilently(ClassLoader classLoader, String className) {
        if (classLoader == null) {
            return null;
        }
        try {
            return Class.forName(className, false, classLoader);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String invokeStringMethod(Method method, Object target) {
        Object result = invokeObjectMethod(method, target);
        return result != null ? result.toString() : "";
    }

    private static Object invokeObjectMethod(Method method, Object target) {
        if (method == null || target == null) {
            return null;
        }
        try {
            return method.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
