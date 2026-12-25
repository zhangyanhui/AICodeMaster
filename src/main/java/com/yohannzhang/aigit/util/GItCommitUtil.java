package com.yohannzhang.aigit.util;

import com.intellij.openapi.diff.impl.patch.FilePatch;
import com.intellij.openapi.diff.impl.patch.IdeaTextPatchBuilder;
import com.intellij.openapi.diff.impl.patch.UnifiedDiffWriter;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vcs.FilePath;
import com.intellij.openapi.vcs.changes.Change;
import git4idea.repo.GitRepository;
import git4idea.repo.GitRepositoryManager;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.AbstractMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * GItCommitUtil
 *
 * @author hmydk
 */
public class GItCommitUtil {
    private static final Logger log = LoggerFactory.getLogger(GItCommitUtil.class);


    public static String computeDiff(@NotNull List<Change> includedChanges,
                                     @NotNull List<FilePath> unversionedFiles,
                                     @NotNull Project project) {
        StringBuilder diffBuilder = new StringBuilder();

        // 先给出完整的变更文件清单，包含被删除的文件；后续差异内容过长被截断时模型仍能看到全部改动
        appendChangeSummary(diffBuilder, includedChanges, unversionedFiles, project);

        // 处理已版本控制的变更
        String existingDiff = computeDiff(includedChanges, project);
        diffBuilder.append(existingDiff);

        // 处理未版本控制的文件
        for (FilePath unversionedFile : unversionedFiles) {
            diffBuilder.append("[ADD]: ")
                    .append(relativePath(unversionedFile, project))
                    .append("\n");

            try {
                Path filePath = Paths.get(unversionedFile.getPath());
                // 大文件/二进制文件不展开内容，避免提示词膨胀拖慢生成
                if (Files.size(filePath) > 512 * 1024) {
                    diffBuilder.append("（文件过大，已省略内容）\n\n");
                    continue;
                }
                byte[] bytes = Files.readAllBytes(filePath);
                if (isBinary(bytes)) {
                    diffBuilder.append("（二进制文件，已省略内容）\n\n");
                    continue;
                }
                String content = new String(bytes, StandardCharsets.UTF_8);
                diffBuilder.append("+++ ")
                        .append(relativePath(unversionedFile, project))
                        .append("\n");
                // 将文件内容作为新增的内容，最多展开 200 行
                String[] lines = content.split("\n");
                int limit = Math.min(lines.length, 200);
                for (int i = 0; i < limit; i++) {
                    diffBuilder.append("+ ").append(lines[i]).append("\n");
                }
                if (lines.length > limit) {
                    diffBuilder.append("...（文件共 " + lines.length + " 行，已截断）\n");
                }
                diffBuilder.append("\n");
            } catch (IOException e) {
                log.error("Error reading unversioned file: {}", unversionedFile.getPath(), e);
            }
        }

        return diffBuilder.toString();
    }

    private static boolean isBinary(byte[] bytes) {
        int limit = Math.min(bytes.length, 8000);
        for (int i = 0; i < limit; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }

    private static void appendChangeSummary(StringBuilder builder, List<Change> changes,
                                            List<FilePath> unversionedFiles, Project project) {
        if (changes.isEmpty() && unversionedFiles.isEmpty()) {
            return;
        }
        builder.append("Changed files:\n");
        for (Change change : changes) {
            FilePath path = changeFilePath(change);
            if (path == null) {
                continue;
            }
            builder.append("- ").append(changeTypeLabel(change.getType()))
                    .append(' ').append(relativePath(path, project)).append('\n');
        }
        for (FilePath file : unversionedFiles) {
            builder.append("- [ADD] ").append(relativePath(file, project)).append('\n');
        }
        builder.append('\n');
    }

    private static FilePath changeFilePath(Change change) {
        if (change.getAfterRevision() != null) {
            return change.getAfterRevision().getFile();
        }
        if (change.getBeforeRevision() != null) {
            return change.getBeforeRevision().getFile();
        }
        return null;
    }

    private static String changeTypeLabel(Change.Type type) {
        if (type == null) {
            return "[CHANGE]";
        }
        switch (type) {
            case NEW:
                return "[ADD]";
            case DELETED:
                return "[DELETE]";
            case MOVED:
                return "[MOVE]";
            case MODIFICATION:
                return "[MODIFY]";
            default:
                return "[CHANGE]";
        }
    }

    private static String relativePath(FilePath file, Project project) {
        String path = file.getPath().replace('\\', '/');
        String base = project.getBasePath();
        if (base != null) {
            String normalizedBase = base.replace('\\', '/');
            if (!normalizedBase.endsWith("/")) {
                normalizedBase += "/";
            }
            if (path.startsWith(normalizedBase)) {
                return path.substring(normalizedBase.length());
            }
        }
        return path;
    }

    public static String computeDiff(@NotNull List<Change> includedChanges, @NotNull Project project) {
        GitRepositoryManager gitRepositoryManager = GitRepositoryManager.getInstance(project);
        StringBuilder diffBuilder = new StringBuilder();

        // 按仓库分组处理变更
        Map<GitRepository, List<Change>> changesByRepository = includedChanges.stream()
                .map(change -> {
                    if (change.getVirtualFile() != null) {
                        GitRepository repository = gitRepositoryManager
                                .getRepositoryForFileQuick(change.getVirtualFile());
                        if (repository != null) {
                            return new AbstractMap.SimpleEntry<>(repository, change);
                        }
                    }
                    return null;
                })
                .filter(Objects::nonNull)
                .collect(Collectors.groupingBy(Map.Entry::getKey,
                        Collectors.mapping(Map.Entry::getValue, Collectors.toList())));

        // 处理每个仓库的变更
        for (Map.Entry<GitRepository, List<Change>> entry : changesByRepository.entrySet()) {
            GitRepository repository = entry.getKey();
            List<Change> changes = entry.getValue();

            if (repository != null) {
                try {
                    // 构建文件补丁
                    List<FilePatch> filePatches = IdeaTextPatchBuilder.buildPatch(
                            project,
                            changes,
                            repository.getRoot().toNioPath(),
                            false,
                            true);

                    // 添加仓库信息
//                    diffBuilder.append("Repository: ").append(repository.getRoot().getName()).append("\n\n");

                    // 处理每个文件的变更
                    for (FilePatch patch : filePatches) {
                        String filePath = patch.getBeforeName();
                        String changeType = getChangeType(changes, filePath);

                        diffBuilder.append(changeType)
                                .append(": ")
                                .append(filePath)
                                .append("\n");

                        // 使用StringWriter获取差异内容
                        StringWriter stringWriter = new StringWriter();
                        UnifiedDiffWriter.write(project, List.of(patch), stringWriter, "\n", null);
                        String diffContent = stringWriter.toString();

                        diffBuilder.append(diffContent).append("\n");
                    }
                } catch (Exception e) {
                    log.error("Error computing diff", e);
                }
            }
        }

        return diffBuilder.toString();
    }

    private static String getChangeType(List<Change> changes, String filePath) {
        for (Change change : changes) {
            if (change.getVirtualFile() != null &&
                    change.getVirtualFile().getPath().endsWith(filePath)) {
                switch (change.getType()) {
                    case NEW:
                        return "[ADD]";
                    case DELETED:
                        return "[DELETE]";
                    case MOVED:
                        return "[MOVE]";
                    case MODIFICATION:
                        return "[MODIFY]";
                }
            }
        }
        return "[UNKNOWN]";
    }
}
