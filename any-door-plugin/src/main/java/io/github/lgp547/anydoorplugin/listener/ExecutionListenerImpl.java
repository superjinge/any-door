package io.github.lgp547.anydoorplugin.listener;

import com.intellij.execution.ExecutionListener;
import com.intellij.execution.configurations.RunConfiguration;
import com.intellij.execution.configurations.RunProfile;
import com.intellij.execution.process.BaseOSProcessHandler;
import com.intellij.execution.process.KillableColoredProcessHandler;
import com.intellij.execution.process.ProcessHandler;
import com.intellij.execution.runners.ExecutionEnvironment;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.projectRoots.Sdk;
import com.intellij.openapi.roots.ProjectRootManager;
import io.github.lgp547.anydoorplugin.settings.AnyDoorSettingsState;
import io.github.lgp547.anydoorplugin.util.NotifierUtil;
import io.github.lgp547.anydoorplugin.util.RuntimeUtil;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.jetbrains.annotations.NotNull;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

public class ExecutionListenerImpl implements ExecutionListener {

    private static final Logger log = Logger.getInstance(ExecutionListenerImpl.class);

    @Override
    public void processStarting(@NotNull String executorId, @NotNull ExecutionEnvironment env, @NotNull ProcessHandler handler) {
        fillRunProjectPid(env, handler);
    }

    private void fillRunProjectPid(@NotNull ExecutionEnvironment env, @NotNull ProcessHandler handler) {
        Project project = env.getProject();
        try {
            RunProfile runProfile = env.getRunProfile();
            String runClassName = runProfile.getClass().getName();
            boolean isTomcat = isTomcatRunProfile(runProfile, runClassName);
            if (!isTomcat
                    && !StringUtils.endsWith(runClassName, "SpringBootApplicationRunConfiguration")
                    && !StringUtils.endsWithIgnoreCase(runClassName, "ApplicationConfiguration")) {
                log.debug("fillRunProjectPid runClassName is not match {}", runClassName);
                return;
            }
            AnyDoorSettingsState anyDoorSettingsState = AnyDoorSettingsState.getAnyDoorSettingsState(project);
            if (handler instanceof KillableColoredProcessHandler.Silent) {
                anyDoorSettingsState.pid = ((KillableColoredProcessHandler.Silent) handler).getProcess().pid();
                return;
            }
            if (handler instanceof BaseOSProcessHandler) {
                Process process = ((BaseOSProcessHandler) handler).getProcess();
                ProcessHandle handle = process.toHandle();
                if (isJavaProcess(handle)) {
                    anyDoorSettingsState.pid = process.pid();
                    return;
                }
                // Tomcat 启动脚本可能是 shell 进程，异步探测其 Java 子进程或通过 jps 匹配 Bootstrap
                String basePath = resolveSdkBinPath(project);
                CompletableFuture.runAsync(() -> resolveTomcatOrProcessPidAsync(anyDoorSettingsState, handle, basePath, isTomcat, runProfile.getName()));
                return;
            }

            log.debug("fillRunProjectPid !handler instanceof BaseOSProcessHandler");
            String basePath = resolveSdkBinPath(project);
            if (isTomcat) {
                CompletableFuture.runAsync(() -> resolveTomcatOrProcessPidAsync(anyDoorSettingsState, null, basePath, true, runProfile.getName()));
            } else {
                String projectPid = RuntimeUtil.getProjectPid(basePath, runProfile.getName());
                anyDoorSettingsState.pid = NumberUtils.toLong(projectPid);
            }
        } catch (Exception e) {
            NotifierUtil.notifyError(project, "fill run project pid fail: " + e.getMessage());
        }
    }

    private static boolean isTomcatRunProfile(RunProfile runProfile, String runClassName) {
        if (StringUtils.containsIgnoreCase(runClassName, "Tomcat")
                || StringUtils.equals(runClassName, "com.intellij.javaee.run.configuration.CommonStrategy")) {
            return true;
        }
        if (runProfile instanceof RunConfiguration) {
            String typeId = ((RunConfiguration) runProfile).getType().getId();
            return StringUtils.containsIgnoreCase(typeId, "Tomcat");
        }
        return false;
    }

    private static String resolveSdkBinPath(Project project) {
        Sdk projectSdk = ProjectRootManager.getInstance(project).getProjectSdk();
        if (projectSdk != null && StringUtils.isNotBlank(projectSdk.getHomePath())) {
            return projectSdk.getHomePath() + "/bin/";
        }
        return "";
    }

    private static void resolveTomcatOrProcessPidAsync(
            AnyDoorSettingsState state,
            ProcessHandle rootHandle,
            String basePath,
            boolean isTomcat,
            String profileName
    ) {
        for (int i = 0; i < 12; i++) {
            if (rootHandle != null && rootHandle.isAlive()) {
                if (isJavaProcess(rootHandle)) {
                    state.pid = rootHandle.pid();
                    return;
                }
                Optional<ProcessHandle> javaChild = rootHandle.descendants()
                        .filter(ExecutionListenerImpl::isJavaProcess)
                        .findFirst();
                if (javaChild.isPresent()) {
                    state.pid = javaChild.get().pid();
                    return;
                }
            }
            String pidStr = isTomcat ? RuntimeUtil.getTomcatPid(basePath) : RuntimeUtil.getProjectPid(basePath, profileName);
            long pid = NumberUtils.toLong(pidStr, -1L);
            if (pid > 0) {
                state.pid = pid;
                return;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static boolean isJavaProcess(ProcessHandle handle) {
        return handle.info().command()
                .map(cmd -> StringUtils.endsWithIgnoreCase(cmd, "/java")
                        || StringUtils.endsWithIgnoreCase(cmd, "\\java.exe")
                        || StringUtils.equalsIgnoreCase(cmd, "java"))
                .orElse(false);
    }
}
