package io.github.lgp547.anydoorplugin;

import com.google.gson.JsonObject;
import io.github.lgp547.anydoor.common.dto.AnyDoorRunDto;
import io.github.lgp547.anydoor.common.util.AnyDoorClassUtil;
import io.github.lgp547.anydoor.core.AnyDoorHandlerMethod;
import io.github.lgp547.anydoor.core.AnyDoorService;
import io.github.lgp547.anydoor.util.JsonUtil;
import io.github.lgp547.anydoorplugin.action.AnyDoorPerformed;
import io.github.lgp547.anydoorplugin.settings.AnyDoorSettingsState;
import junit.framework.TestCase;

import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

public class MdcTraceInjectionTest extends TestCase {

    private Path tempDir;
    private URLClassLoader isolatedWebappLoader;
    private Class<?> mdcClass;
    private Class<?> serviceClass;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        tempDir = Files.createTempDirectory("any-door-mdc-test");
        Path slf4jDir = tempDir.resolve("org/slf4j");
        Path demoDir = tempDir.resolve("demo/mdc");
        Files.createDirectories(slf4jDir);
        Files.createDirectories(demoDir);

        String mdcSource = "package org.slf4j;\n"
                + "import java.util.HashMap;\n"
                + "import java.util.Map;\n"
                + "public class MDC {\n"
                + "    private static final ThreadLocal<Map<String, String>> CONTEXT = ThreadLocal.withInitial(HashMap::new);\n"
                + "    public static void put(String key, String val) { CONTEXT.get().put(key, val); }\n"
                + "    public static String get(String key) { return CONTEXT.get().get(key); }\n"
                + "    public static void remove(String key) { CONTEXT.get().remove(key); }\n"
                + "    public static void clear() { CONTEXT.get().clear(); }\n"
                + "}\n";

        String serviceSource = "package demo.mdc;\n"
                + "import org.slf4j.MDC;\n"
                + "public class TraceService {\n"
                + "    public String readTid() { return MDC.get(\"tid\"); }\n"
                + "    public String readTraceId() { return MDC.get(\"traceId\"); }\n"
                + "    public String readMdc(String key) { return MDC.get(key); }\n"
                + "}\n";

        Path mdcFile = slf4jDir.resolve("MDC.java");
        Path serviceFile = demoDir.resolve("TraceService.java");
        Files.writeString(mdcFile, mdcSource, StandardCharsets.UTF_8);
        Files.writeString(serviceFile, serviceSource, StandardCharsets.UTF_8);

        String javacBin = System.getProperty("java.home") + File.separator + "bin" + File.separator + "javac";
        Process process = new ProcessBuilder(
                javacBin,
                "-parameters",
                "-d", tempDir.toString(),
                mdcFile.toString(),
                serviceFile.toString()
        ).inheritIO().start();
        assertEquals(0, process.waitFor());

        isolatedWebappLoader = new URLClassLoader(
                new URL[]{tempDir.toUri().toURL()},
                ClassLoader.getPlatformClassLoader()
        );
        mdcClass = Class.forName("org.slf4j.MDC", true, isolatedWebappLoader);
        serviceClass = Class.forName("demo.mdc.TraceService", true, isolatedWebappLoader);
    }

    @Override
    protected void tearDown() throws Exception {
        if (mdcClass != null) {
            mdcClass.getMethod("clear").invoke(null);
        }
        if (isolatedWebappLoader != null) {
            isolatedWebappLoader.close();
        }
        if (tempDir != null) {
            deleteRecursively(tempDir.toFile());
        }
        super.tearDown();
    }

    public void testMdcInjectedAndCleanedWhenEnabledWithCustomKey() throws Exception {
        Object serviceInstance = serviceClass.getDeclaredConstructor().newInstance();
        Method method = AnyDoorClassUtil.getMethod(serviceClass, "readTid", Collections.emptyList());

        AnyDoorRunDto dto = new AnyDoorRunDto();
        dto.setSync(true);
        dto.setEnableMdcTrace(true);
        dto.setMdcTraceKey("tid");
        dto.setContent("{}");

        AnyDoorService anyDoorService = new AnyDoorService();
        Object result = anyDoorService.doRun(dto, method, serviceInstance, () -> {}, () -> {});
        assertNotNull(result);
        String traceId = result.toString();
        assertTrue("Expected anydoor- prefix, got: " + traceId, traceId.startsWith("anydoor-"));

        // Must be cleaned up after invocation
        assertNull(mdcClass.getMethod("get", String.class).invoke(null, "tid"));
    }

    public void testMdcNotOverwrittenWhenAlreadyPresent() throws Exception {
        Object serviceInstance = serviceClass.getDeclaredConstructor().newInstance();
        Method method = AnyDoorClassUtil.getMethod(serviceClass, "readMdc", List.of("java.lang.String"));

        Method putMethod = mdcClass.getMethod("put", String.class, String.class);
        Method getMethod = mdcClass.getMethod("get", String.class);
        putMethod.invoke(null, "X-B3-TraceId", "existing-trace-999");

        AnyDoorHandlerMethod handlerMethod = new AnyDoorHandlerMethod(serviceInstance, method);
        handlerMethod.setMdcTrace(true, "X-B3-TraceId");
        Object result = handlerMethod.doInvoke(() -> {}, new Object[]{"X-B3-TraceId"});

        assertEquals("existing-trace-999", result);
        assertEquals("existing-trace-999", getMethod.invoke(null, "X-B3-TraceId"));
    }

    public void testMdcNotInjectedWhenDisabled() throws Exception {
        Object serviceInstance = serviceClass.getDeclaredConstructor().newInstance();
        Method method = AnyDoorClassUtil.getMethod(serviceClass, "readTraceId", Collections.emptyList());

        AnyDoorRunDto dto = new AnyDoorRunDto();
        dto.setSync(true);
        dto.setEnableMdcTrace(false);
        dto.setMdcTraceKey("traceId");
        dto.setContent("{}");

        AnyDoorService anyDoorService = new AnyDoorService();
        Object result = anyDoorService.doRun(dto, method, serviceInstance, () -> {}, () -> {});
        assertNull(result);
    }

    public void testSettingsAndDtoSerialization() {
        AnyDoorSettingsState state = new AnyDoorSettingsState();
        assertFalse(Boolean.TRUE.equals(state.enableMdcTrace));
        assertEquals("traceId", state.resolveMdcTraceKey());

        state.enableMdcTrace = true;
        state.mdcTraceKey = "  customTraceId  ";
        JsonObject json = AnyDoorPerformed.buildJsonDtoObject(
                "/tmp/project",
                "demo.Service",
                "ping",
                Collections.emptyList(),
                "{}",
                state,
                null
        );

        AnyDoorRunDto parsed = JsonUtil.toJavaBean(json.toString(), AnyDoorRunDto.class);
        assertEquals(Boolean.TRUE, parsed.getEnableMdcTrace());
        assertEquals("customTraceId", parsed.getMdcTraceKey());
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
