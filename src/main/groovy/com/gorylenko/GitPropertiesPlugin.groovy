package com.gorylenko

import groovy.transform.ToString
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.ProjectLayout
import org.gradle.api.plugins.BasePlugin
import org.gradle.api.plugins.JavaPlugin
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer

class GitPropertiesPlugin implements Plugin<Project> {

    private static final String EXTENSION_NAME = "gitProperties"
    static final String DEFAULT_OUTPUT_DIR = "generated/resources/git"

    @Override
    void apply(Project project) {
        def extension = project.extensions.create(EXTENSION_NAME, GitPropertiesPluginExtension, project)
        def task = project.tasks.register(GenerateGitPropertiesTask.TASK_NAME, GenerateGitPropertiesTask) {
            group = BasePlugin.BUILD_GROUP
        }

        // Register the extProperty in project.ext after the configuration phase is complete.
        // This ensures that extProperty is read from the extension only after all user
        // configuration blocks (including gitProperties { extProperty = '…' }) have run,
        // regardless of the order in which build script blocks appear.
        //
        // The gitPropsMap HashMap is pre-registered here so that other tasks configured at
        // configuration time (e.g. bootJar attributes) get a reference to the same object;
        // GenerateGitPropertiesTask.generate() then fills it in-place via putAll().
        project.afterEvaluate {
            if (extension.extProperty) {
                def gitPropsMap = task.get().gitPropsMap
                project.ext[extension.extProperty] = gitPropsMap
            }
        }

        // if Java plugin is applied, execute this task automatically when "classes" task is executed
        // see https://guides.gradle.org/implementing-gradle-plugins/#reacting_to_plugins
        project.plugins.withType(JavaPlugin) {
            project.tasks.named(JavaPlugin.CLASSES_TASK_NAME).configure {
                dependsOn(task)
            }

            // if Java plugin is used, this method will be called to register gitPropertiesResourceDir to classpath
            // at the end of evaluation phase (to make sure extension values are set)
            project.afterEvaluate {
                if (extension.gitPropertiesDir.present) {
                    project.logger.warn(
                        "gradle-git-properties: 'gitPropertiesDir' is deprecated and will be removed in a future version. " +
                        "Use 'gitPropertiesResourceDir' instead.")
                }
                if (!extension.gitPropertiesDir.present) {
                    String gitPropertiesDir = getGitPropertiesDir(extension, project.layout).asFile.absolutePath
                    def sourceSets = project.extensions.getByType(SourceSetContainer)
                    // builtBy carries the dependency on generateGitProperties to every consumer of
                    // main resources (processResources, sourcesJar, ...), not just processResources
                    sourceSets.named(SourceSet.MAIN_SOURCE_SET_NAME).configure {
                        it.resources.srcDir(project.files(gitPropertiesDir).builtBy(task))
                    }
                    // Kept for builds that drop the directory from main resources and copy it
                    // into processResources themselves
                    project.tasks.named(JavaPlugin.PROCESS_RESOURCES_TASK_NAME).configure {
                        dependsOn(task)
                    }
                }
            }
        }
    }

    static Directory getGitPropertiesDir(GitPropertiesPluginExtension extension, ProjectLayout layout) {
        if (extension.gitPropertiesResourceDir.present) {
            return extension.gitPropertiesResourceDir.get()
        } else if (extension.gitPropertiesDir.present) {
            return extension.gitPropertiesDir.get()
        } else {
            return layout.buildDirectory.dir(DEFAULT_OUTPUT_DIR).get()
        }
    }
}

@ToString(includeNames=true)
class GitPropertiesPluginExtension {
    /** @deprecated Use {@link #gitPropertiesResourceDir} instead. */
    @Deprecated
    final DirectoryProperty gitPropertiesDir
    final DirectoryProperty gitPropertiesResourceDir
    String gitPropertiesName = "git.properties"
    final DirectoryProperty dotGitDirectory
    List keys = GitProperties.standardProperties
    Map<String, Object> customProperties = [:]
    String dateFormat = "yyyy-MM-dd'T'HH:mm:ssZ"
    String dateFormatTimeZone
    String branch
    String extProperty
    boolean failOnNoGitDirectory = true
    boolean force
    int commitIdAbbrevLength = 7

    void setCommitIdAbbrevLength(int length) {
        if (length < 2 || length > 40) {
            throw new IllegalArgumentException(
                "commitIdAbbrevLength must be between 2 and 40, got: ${length}")
        }
        this.commitIdAbbrevLength = length
    }

    void setGitPropertiesName(String name) {
        if (name == null) {
            throw new IllegalArgumentException("gitPropertiesName must not be null")
        }
        def segments = name.split("[/\\\\]") as List
        if (name.startsWith("/") || segments.contains("..")) {
            throw new IllegalArgumentException(
                "gitPropertiesName must be a relative path that stays under gitPropertiesResourceDir, got: '${name}'")
        }
        this.gitPropertiesName = name
    }

    GitPropertiesPluginExtension(Project project) {
        gitPropertiesDir = project.objects.directoryProperty()
        gitPropertiesResourceDir = project.objects.directoryProperty()
        dotGitDirectory = project.objects.directoryProperty().convention(findGitDirectory(project))
    }
    
    private static Directory findGitDirectory(Project project) {
        // Walk up the filesystem from the current project directory
        // This handles: single project, multi-project, and monorepo scenarios
        File currentDir = project.projectDir
        while (currentDir != null) {
            File gitFile = new File(currentDir, ".git")
            if (gitFile.exists()) {
                if (gitFile.isFile()) {
                    // Worktree - resolve the actual git directory
                    def resolvedGitDir = resolveWorktreeGitDir(gitFile, project)
                    if (resolvedGitDir != null) {
                        return resolvedGitDir
                    }
                } else if (gitFile.isDirectory()) {
                    // Regular .git directory
                    return project.layout.projectDirectory.dir(gitFile.absolutePath)
                }
            }
            currentDir = currentDir.parentFile
        }

        // Fallback to current project's .git directory (original behavior)
        return project.layout.projectDirectory.dir(".git")
    }
    
    private static Directory resolveWorktreeGitDir(File gitFile, Project project) {
        // For worktrees, the .git file contains "gitdir: <path>" pointing to the
        // worktree-specific git directory (inside .git/worktrees/<name>/ of the main repo).
        //
        // We return the resolved gitdir (which IS a directory, e.g., .git/worktrees/<name>/).
        // RepositoryFactory.open() handles this worktree gitdir specially.
        def lines = gitFile.readLines()
        def gitDirLine = lines.find { it.startsWith("gitdir: ") }

        if (gitDirLine) {
            def gitPath = gitDirLine.substring("gitdir: ".length()).trim()

            // Convert to File to handle both absolute and relative paths
            File gitDir
            if (new File(gitPath).isAbsolute()) {
                gitDir = new File(gitPath)
            } else {
                // Relative path - resolve relative to the .git file's parent directory
                gitDir = new File(gitFile.parentFile, gitPath).canonicalFile
            }

            // Return the worktree's gitdir
            return project.layout.projectDirectory.dir(gitDir.absolutePath)
        }

        return null
    }

    void customProperty(String name, Object value) {
        customProperties.put(name, value)
    }
}
