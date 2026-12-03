package io.github.lgp547.anydoorplugin;

import com.sun.tools.attach.AgentLoadException;
import io.github.lgp547.anydoor.attach.AnyDoorAttach;
import io.github.lgp547.anydoor.common.util.AnyDoorClassUtil;
import io.github.lgp547.anydoor.core.AnyDoorHandlerMethod;
import io.github.lgp547.anydoorplugin.util.RuntimeUtil;
import io.github.lgp547.anydoorplugin.util.VmUtil;
import junit.framework.TestCase;

import java.io.File;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class TomcatCompatibilityTest extends TestCase {

    private Path tempDir;
    private URLClassLoader isolatedWebappLoader;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        tempDir = Files.createTempDirectory("any-door-tomcat-test");
        Path pkgDir = tempDir.resolve("demo/webapp");
        Files.createDirectories(pkgDir);

        String dtoSource = "package demo.webapp;\n"
                + "public class WebDto {\n"
                + "    private String value;\n"
                + "    public String getValue() { return value; }\n"
                + "    public void setValue(String value) { this.value = value; }\n"
                + "}\n";
        String serviceSource = "package demo.webapp;\n"
                + "public class WebService {\n"
                + "    public String echo(String s) { return s; }\n"
                + "    public ClassLoader echo(WebDto dto) { return Thread.currentThread().getContextClassLoader(); }\n"
                + "}\n";
        String lazySource = "package demo.webapp;\n"
                + "public class LazyRebelService {\n"
                + "    public String ping() { return \"pong\"; }\n"
                + "}\n";

        Path dtoFile = pkgDir.resolve("WebDto.java");
        Path serviceFile = pkgDir.resolve("WebService.java");
        Path lazyFile = pkgDir.resolve("LazyRebelService.java");
        Files.writeString(dtoFile, dtoSource, StandardCharsets.UTF_8);
        Files.writeString(serviceFile, serviceSource, StandardCharsets.UTF_8);
        Files.writeString(lazyFile, lazySource, StandardCharsets.UTF_8);

        String javacBin = System.getProperty("java.home") + File.separator + "bin" + File.separator + "javac";
        Process process = new ProcessBuilder(
                javacBin,
                "-d", tempDir.toString(),
                dtoFile.toString(),
                serviceFile.toString(),
                lazyFile.toString()
        ).inheritIO().start();
        assertEquals(0, process.waitFor());

        // Parent is platform/ext classloader so AppClassLoader cannot see demo.webapp.*
        isolatedWebappLoader = new URLClassLoader(
                new URL[]{tempDir.toUri().toURL()},
                ClassLoader.getPlatformClassLoader()
        );
    }

    @Override
    protected void tearDown() throws Exception {
        if (isolatedWebappLoader != null) {
            isolatedWebappLoader.close();
        }
        if (tempDir != null) {
            deleteRecursively(tempDir.toFile());
        }
        super.tearDown();
    }

    public void testFindTargetClassAndOverloadedMethodInIsolatedClassLoader() throws Exception {
        Class<?> webDtoClass = Class.forName("demo.webapp.WebDto", true, isolatedWebappLoader);
        Class<?> webServiceClass = Class.forName("demo.webapp.WebService", true, isolatedWebappLoader);

        Instrumentation inst = (Instrumentation) Proxy.newProxyInstance(
                Instrumentation.class.getClassLoader(),
                new Class<?>[]{Instrumentation.class},
                (proxy, method, args) -> {
                    if ("getAllLoadedClasses".equals(method.getName())) {
                        return new Class<?>[]{webDtoClass, webServiceClass};
                    }
                    throw new UnsupportedOperationException(method.getName());
                }
        );

        // 1. 已加载在隔离 ClassLoader 中的类应被找到
        Class<?> foundService = AnyDoorAttach.findTargetClass(inst, "demo.webapp.WebService");
        assertSame(webServiceClass, foundService);

        // 2. 重载方法应使用目标类所属的 ClassLoader 解析参数类型
        Method overloaded = AnyDoorClassUtil.getMethod(
                foundService,
                "echo",
                List.of("demo.webapp.WebDto")
        );
        assertEquals(1, overloaded.getParameterCount());
        assertSame(webDtoClass, overloaded.getParameterTypes()[0]);

        // 3. 尚未加载的类（如 JRebel 新编译类或懒加载类）应通过已存在的隔离 ClassLoader 加载
        Class<?> lazyClass = AnyDoorAttach.findTargetClass(inst, "demo.webapp.LazyRebelService");
        assertEquals("demo.webapp.LazyRebelService", lazyClass.getName());
        assertSame(isolatedWebappLoader, lazyClass.getClassLoader());
    }

    public void testHandlerMethodSetsTargetTcclDuringInvokeAndRestoresAfterwards() throws Exception {
        Class<?> webDtoClass = Class.forName("demo.webapp.WebDto", true, isolatedWebappLoader);
        Class<?> webServiceClass = Class.forName("demo.webapp.WebService", true, isolatedWebappLoader);
        Object serviceInstance = webServiceClass.getDeclaredConstructor().newInstance();
        Object dtoInstance = webDtoClass.getDeclaredConstructor().newInstance();
        Method method = AnyDoorClassUtil.getMethod(webServiceClass, "echo", List.of("demo.webapp.WebDto"));

        ClassLoader callerTccl = Thread.currentThread().getContextClassLoader();
        AnyDoorHandlerMethod handlerMethod = new AnyDoorHandlerMethod(serviceInstance, method);
        Object invokedTccl = handlerMethod.doInvoke(() -> {}, new Object[]{dtoInstance});

        assertSame(isolatedWebappLoader, invokedTccl);
        assertSame(callerTccl, Thread.currentThread().getContextClassLoader());
    }

    public void testParseTomcatPidFromJps() {
        String jpsOutput = "12345 Jps\n"
                + "23456 com.intellij.idea.Main\n"
                + "34567 Bootstrap\n";
        assertEquals("34567", RuntimeUtil.parseTomcatPidFromJps(jpsOutput));
        assertEquals("", RuntimeUtil.parseTomcatPidFromJps("12345 Jps\n"));
    }

    public void testIgnorableAgentLoadExceptionForJdk21PlusToJdk8() {
        assertTrue(VmUtil.isIgnorableAgentLoadException(new AgentLoadException("0")));
        assertTrue(VmUtil.isIgnorableAgentLoadException(new AgentLoadException("Failed to load agent library: 0")));
        assertFalse(VmUtil.isIgnorableAgentLoadException(new AgentLoadException("Failed to load agent library: 102")));
        assertFalse(VmUtil.isIgnorableAgentLoadException(new AgentLoadException("Failed to load agent library: 10")));
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        file.delete();
    }
}
