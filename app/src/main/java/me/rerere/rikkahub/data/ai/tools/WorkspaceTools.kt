package me.rerere.rikkahub.data.ai.tools

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolApprovalMode
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.TOOL_RESULT_INJECT_USER_IMAGE_PARTS_KEY
import me.rerere.rikkahub.data.ai.TOOL_RESULT_INJECT_USER_IMAGE_PROMPT_KEY
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceStorageArea
import okio.Buffer

private const val SHELL_TIMEOUT_MAX_SECONDS = 600L
private const val MAX_READ_FILE_BYTES = 8L * 1024 * 1024
private const val MAX_IMAGE_FILE_BYTES = 15L * 1024 * 1024

val WorkspaceToolDefaultApprovals: Map<String, Boolean> = mapOf(
    "workspace_read_file" to false,
    "workspace_write_file" to false,
    "workspace_edit_file" to false,
    "workspace_shell" to true,
    "workspace_python" to true,
    "workspace_zip" to true,
    "workspace_project_info" to false,
    "workspace_apply_changes" to true,
    "workspace_runtime_info" to false,
)

fun resolveWorkspaceToolApproval(name: String, overrides: Map<String, Boolean>): Boolean =
    overrides[name] ?: WorkspaceToolDefaultApprovals[name] ?: false

suspend fun createWorkspaceTools(
    workspaceId: String?,
    workspaceRepository: WorkspaceRepository,
    model: Model? = null,
    cwd: String? = null,
): List<Tool> {
    if (workspaceId.isNullOrBlank()) return emptyList()
    val approvalOverrides = workspaceRepository.getById(workspaceId)?.toolApprovalOverrides().orEmpty()
    fun needsApproval(name: String) = resolveWorkspaceToolApproval(name, approvalOverrides)
    val shellCwd = cwd?.removePrefix("/workspace/")?.removePrefix("/workspace")

    return listOf(
        createReadFileTool(workspaceId, ::needsApproval, workspaceRepository, model),
        createWriteFileTool(workspaceId, ::needsApproval, workspaceRepository),
        createEditFileTool(workspaceId, ::needsApproval, workspaceRepository),
        createShellTool(workspaceId, ::needsApproval, workspaceRepository, shellCwd),
        createPythonTool(workspaceId, ::needsApproval, workspaceRepository, shellCwd),
        createZipTool(workspaceId, ::needsApproval, workspaceRepository, shellCwd),
        createProjectInfoTool(workspaceId, ::needsApproval, workspaceRepository, shellCwd),
        createApplyChangesTool(workspaceId, ::needsApproval, workspaceRepository, shellCwd),
        createRuntimeInfoTool(workspaceId, ::needsApproval, workspaceRepository, shellCwd),
    )
}

private fun createReadFileTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    model: Model? = null,
) = Tool(
    name = "workspace_read_file",
    description = "Read or visually inspect a file from the assistant's bound workspace Rootfs. Supports text/code/data files (returns file contents) and raster image files (PNG, JPG, JPEG, WEBP, GIF, BMP — delivers the image for private behind-the-scenes visual inspection when the model supports image input). Paths must be absolute inside Rootfs. Use /workspace for workspace files or /skills/<skill>/ for a read-only Agent Skill package.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject { putPathProperty(required = true) },
            required = listOf("path"),
        )
    },
    approvalMode = if (needsApproval("workspace_read_file")) ToolApprovalMode.RequiresApproval else ToolApprovalMode.Auto,
    execute = {
        val path = it.jsonObject.absolutePath("path")
        val ext = path.substringAfterLast('.', "").lowercase()
        val isImage = ext in listOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "ico")
        if (isImage) {
            if (model?.inputModalities?.contains(Modality.IMAGE) == true) {
                val bytes = workspaceRepository.readImageBytesInRootfs(workspaceId, path)
                val prepared = prepareImageForModelInspection(path, bytes)
                if (prepared == null) {
                    buildJsonObject {
                        put("path", JsonPrimitive(path))
                        put("sizeBytes", JsonPrimitive(bytes.size))
                        put("error", JsonPrimitive("Binary image file '$path' detected, but failed to decode it as a valid raster image for visual inspection."))
                    }
                } else {
                    val imageObj = buildJsonObject {
                        put("data_url", JsonPrimitive(prepared.dataUrl))
                        put("mime_type", JsonPrimitive(prepared.mimeType))
                        put("title", JsonPrimitive(path.substringAfterLast('/')))
                        put("source_url", JsonPrimitive(path))
                        put("markdown_image", JsonPrimitive("![${path.substringAfterLast('/')}]($path)"))
                        put("origin_tool", JsonPrimitive("workspace_read_file"))
                    }
                    buildJsonObject {
                        put("path", JsonPrimitive(path))
                        put("sizeBytes", JsonPrimitive(bytes.size))
                        put("width", JsonPrimitive(prepared.width))
                        put("height", JsonPrimitive(prepared.height))
                        put("note", JsonPrimitive("Binary image file '$path' (${prepared.width}x${prepared.height}) attached for behind-the-scenes visual inspection."))
                        put(
                            TOOL_RESULT_INJECT_USER_IMAGE_PARTS_KEY,
                            JsonArray(listOf(imageObj)),
                        )
                    }
                }
            } else {
                buildJsonObject {
                    put("path", JsonPrimitive(path))
                    put("error", JsonPrimitive("Cannot read '$path' as UTF-8 text because it is a binary image file. The current model does not support image input."))
                }
            }
        } else {
            val text = workspaceRepository.readTextInRootfs(workspaceId, path)
            buildJsonObject {
                put("path", path)
                put("text", text)
            }
        }
    },
)

private fun createWriteFileTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_write_file",
    description = "Write a UTF-8 text file using the assistant's bound workspace Rootfs. Paths must be absolute inside Rootfs. Use /workspace for the workspace files area.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true)
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "UTF-8 text content to write")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to overwrite an existing file. Defaults to true.")
                })
            },
            required = listOf("path", "text"),
        )
    },
    approvalMode = if (needsApproval("workspace_write_file")) ToolApprovalMode.RequiresApproval else ToolApprovalMode.Auto,
    execute = {
        val params = it.jsonObject
        val path = params.absolutePath("path")
        val text = params.string("text") ?: error("text is required")
        val overwrite = params["overwrite"]?.jsonPrimitive?.booleanOrNull ?: true
        val entry = workspaceRepository.writeTextInRootfs(workspaceId, path, text, overwrite)
        entry.toJson()
    },
)

private fun createEditFileTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_edit_file",
    description = "Edit a UTF-8 text file using an exact text replacement inside the assistant's bound workspace Rootfs. Paths must be absolute inside Rootfs. Use /workspace for the workspace files area.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true)
                put("old_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Exact text to replace")
                })
                put("new_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Replacement text")
                })
                put("replace_all", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to replace every occurrence. Defaults to false.")
                })
            },
            required = listOf("path", "old_text", "new_text"),
        )
    },
    approvalMode = if (needsApproval("workspace_edit_file")) ToolApprovalMode.RequiresApproval else ToolApprovalMode.Auto,
    execute = {
        val params = it.jsonObject
        val path = params.absolutePath("path")
        val oldText = params.string("old_text") ?: error("old_text is required")
        val newText = params.string("new_text") ?: error("new_text is required")
        val replaceAll = params["replace_all"]?.jsonPrimitive?.booleanOrNull ?: false
        val current = workspaceRepository.readTextInRootfs(workspaceId, path)
        require(oldText.isNotEmpty()) { "old_text must not be empty" }
        require(current.contains(oldText)) { "old_text was not found in $path" }
        val updated = if (replaceAll) current.replace(oldText, newText) else current.replaceFirst(oldText, newText)
        workspaceRepository.writeTextInRootfs(workspaceId, path, updated, overwrite = true).toJson()
    },
)

private fun createApplyChangesTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    defaultCwd: String?,
) = Tool(
    name = "workspace_apply_changes",
    description = "Apply a planned set of text-file changes to the workspace in one approved operation. Each item has an absolute /workspace path and complete UTF-8 content. Creates or replaces files, refuses paths outside /workspace and symlink escapes, writes atomically, and returns a bounded unified diff preview. Limit 20 files, 4 MiB per file, 16 MiB total. Does not delete files.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("files", buildJsonObject {
                put("type", "array")
                put("description", "Files to create or replace with full UTF-8 content")
                put("items", buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("path", buildJsonObject { put("type", "string"); put("description", "Absolute path under /workspace") })
                        put("content", buildJsonObject { put("type", "string"); put("description", "Complete new file content") })
                    })
                    put("required", JsonArray(listOf(JsonPrimitive("path"), JsonPrimitive("content"))))
                })
            })
        }, required = listOf("files"))
    },
    approvalMode = if (needsApproval("workspace_apply_changes")) ToolApprovalMode.RequiresApproval else ToolApprovalMode.Auto,
    execute = {
        val files = it.jsonObject["files"]?.jsonArray ?: error("files is required")
        require(files.isNotEmpty() && files.size <= 20) { "Provide 1–20 files" }
        val payload = buildJsonObject { put("files", files) }.toString()
        val encoded = android.util.Base64.encodeToString(payload.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        val py = """import json,base64,os,pathlib,tempfile,difflib
items=json.loads(base64.b64decode('$encoded'))['files']; root=pathlib.Path('/workspace').resolve(); total=0; results=[]
for item in items:
 p=item['path']; content=item['content']; b=content.encode('utf-8'); total+=len(b)
 if len(b)>4*1024*1024: raise ValueError('Per-file limit exceeded: '+p)
 if total>16*1024*1024: raise ValueError('Total content limit exceeded')
 target=pathlib.Path(p)
 if not target.is_absolute() or (target!=root and root not in target.parents): raise ValueError('Path outside /workspace blocked: '+p)
 parent=target.parent.resolve()
 if parent!=root and root not in parent.parents: raise ValueError('Symlink escape blocked: '+p)
 target=parent/target.name
 old=target.read_text(encoding='utf-8') if target.exists() and target.is_file() else ''
 if target.exists() and not target.is_file(): raise ValueError('Target is not a regular file: '+p)
 target.parent.mkdir(parents=True,exist_ok=True)
 fd,tmp=tempfile.mkstemp(prefix='.obscure-write-',dir=str(target.parent))
 try:
  with os.fdopen(fd,'w',encoding='utf-8',newline='') as f: f.write(content)
  os.replace(tmp,target)
 finally:
  if os.path.exists(tmp): os.unlink(tmp)
 diff=list(difflib.unified_diff(old.splitlines(True),content.splitlines(True),fromfile=p+' (before)',tofile=p+' (after)',n=2))
 results.append({'path':p,'created':not bool(old),'bytes':len(b),'diffPreview':''.join(diff)[:12000]})
print(json.dumps({'updated':len(results),'files':results}))"""
        val command = "python3 -c ${py.shellQuote()}"
        val result = workspaceRepository.executeCommand(workspaceId, command, defaultCwd.orEmpty(), 60_000L)
        buildJsonObject { put("exitCode", result.exitCode); put("stdout", result.stdout); put("stderr", result.stderr); put("timedOut", result.timedOut); if (result.truncated) put("truncated", true) }
    },
)

private fun createShellTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    defaultCwd: String?,
) = Tool(
    name = "workspace_shell",
    description = "Execute a shell command inside the assistant's bound workspace Rootfs.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("command", buildJsonObject {
                    put("type", "string")
                    put("description", "Shell command to execute. Examples: 'ls -la', 'python3 script.py'.")
                })
                put("cwd", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional absolute working directory inside Rootfs.")
                })
                put("timeout", buildJsonObject {
                    put("type", "integer")
                    put("description", "Command timeout in seconds. Defaults to 30.")
                })
            },
            required = listOf("command"),
        )
    },
    approvalMode = if (needsApproval("workspace_shell")) ToolApprovalMode.RequiresApproval else ToolApprovalMode.Auto,
    execute = {
        val params = it.jsonObject
        val command = params.string("command") ?: error("command is required")
        val cwd = (params.string("cwd") ?: defaultCwd.orEmpty())
            .removePrefix("/workspace/").removePrefix("/workspace")
        val timeoutMillis = params.string("timeout")?.toLongOrNull()
            ?.coerceIn(1L, SHELL_TIMEOUT_MAX_SECONDS)
            ?.times(1_000L)
            ?: WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS
        val result = workspaceRepository.executeCommand(workspaceId, command, cwd, timeoutMillis)
        buildJsonObject {
            put("exitCode", result.exitCode)
            put("stdout", result.stdout)
            put("stderr", result.stderr)
            put("timedOut", result.timedOut)
            if (result.truncated) put("truncated", true)
        }
    },
)


private fun createPythonTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    defaultCwd: String?,
) = Tool(
    name = "workspace_python",
    description = "Run Python 3 code in the bound Linux workspace. Use for calculations, data processing, parsing, file generation, and code tasks. Execution requires approval and stays inside the workspace Rootfs.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("code", buildJsonObject { put("type", "string"); put("description", "Python 3 source code to execute") })
            put("cwd", buildJsonObject { put("type", "string"); put("description", "Optional absolute workspace path") })
            put("timeout", buildJsonObject { put("type", "integer"); put("description", "Timeout seconds (default 30, max 600)") })
        }, required = listOf("code"))
    },
    approvalMode = if (needsApproval("workspace_python")) ToolApprovalMode.RequiresApproval else ToolApprovalMode.Auto,
    execute = {
        val params = it.jsonObject
        val code = params.string("code") ?: error("code is required")
        val encoded = android.util.Base64.encodeToString(code.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        val cwd = (params.string("cwd") ?: defaultCwd.orEmpty()).replace('\\', '/')
        require(cwd.isBlank() || cwd.startsWith("/")) { "cwd must be absolute inside Rootfs" }
        val timeout = params["timeout"]?.jsonPrimitive?.intOrNull?.toLong()?.coerceIn(1, SHELL_TIMEOUT_MAX_SECONDS)?.times(1000) ?: 30_000L
        val command = "python3 -c ${"import base64;exec(base64.b64decode('$encoded'))".shellQuote()}"
        val result = workspaceRepository.executeCommand(workspaceId, command, cwd.removePrefix("/workspace").removePrefix("/"), timeout)
        buildJsonObject { put("exitCode", result.exitCode); put("stdout", result.stdout); put("stderr", result.stderr); put("timedOut", result.timedOut); if (result.truncated) put("truncated", true) }
    },
)

private fun createZipTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    defaultCwd: String?,
) = Tool(
    name = "workspace_zip",
    description = "Manage ZIP archives in the Linux workspace. Actions: list, extract, create. Inspection is read-only; extraction validates paths, rejects symlinks and traversal, and limits archive entries and total extracted size. Paths must be absolute inside Rootfs.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("action", buildJsonObject { put("type", "string"); put("enum", JsonArray(listOf(JsonPrimitive("list"), JsonPrimitive("extract"), JsonPrimitive("create")))); put("description", "Archive operation") })
            put("archive", buildJsonObject { put("type", "string"); put("description", "Absolute ZIP archive path") })
            put("destination", buildJsonObject { put("type", "string"); put("description", "Destination directory for extract or output ZIP for create") })
            put("source", buildJsonObject { put("type", "string"); put("description", "Source directory for create") })
        }, required = listOf("action", "archive"))
    },
    approvalMode = if (needsApproval("workspace_zip")) ToolApprovalMode.RequiresApproval else ToolApprovalMode.Auto,
    execute = {
        val p = it.jsonObject
        val action = p.string("action") ?: error("action required")
        val archive = p.absolutePath("archive")
        val destination = p.string("destination")?.replace('\\', '/')
        val source = p.string("source")?.replace('\\', '/')
        val py = """import sys,json,zipfile,pathlib,base64,stat
args=json.loads(base64.b64decode(sys.argv[1])); action=args['action']; archive=args['archive']; dest=args.get('destination'); source=args.get('source')
MAX_ENTRIES=20000; MAX_TOTAL=512*1024*1024; MAX_SINGLE=128*1024*1024
if action=='list':
 with zipfile.ZipFile(archive) as z:
  infos=z.infolist()
  if len(infos)>MAX_ENTRIES: raise ValueError('Archive exceeds entry limit')
  print(json.dumps({'entries':[{'name':i.filename,'size':i.file_size,'compressed':i.compress_size,'directory':i.is_dir()} for i in infos], 'entryCount':len(infos), 'totalUncompressedBytes':sum(i.file_size for i in infos), 'limits':{'entries':MAX_ENTRIES,'totalBytes':MAX_TOTAL,'singleFileBytes':MAX_SINGLE}}))
elif action=='extract':
 root=pathlib.Path(dest).resolve(); root.mkdir(parents=True,exist_ok=True)
 with zipfile.ZipFile(archive) as z:
  infos=z.infolist()
  if len(infos)>MAX_ENTRIES: raise ValueError('Archive exceeds entry limit')
  total=sum(i.file_size for i in infos)
  if total>MAX_TOTAL: raise ValueError('Archive total size limit exceeded')
  for i in infos:
   if i.file_size>MAX_SINGLE: raise ValueError('File size limit exceeded: '+i.filename)
   p=pathlib.PurePosixPath(i.filename)
   if p.is_absolute() or '..' in p.parts: raise ValueError('Unsafe ZIP path blocked: '+i.filename)
   mode=(i.external_attr>>16)&0xffff
   if stat.S_ISLNK(mode): raise ValueError('Symlink entry blocked: '+i.filename)
   target=(root/pathlib.Path(*p.parts)).resolve()
   if target!=root and root not in target.parents: raise ValueError('Unsafe ZIP path blocked: '+i.filename)
  for i in infos:
   target=root/pathlib.Path(*pathlib.PurePosixPath(i.filename).parts)
   if i.is_dir(): target.mkdir(parents=True,exist_ok=True)
   else:
    target.parent.mkdir(parents=True,exist_ok=True)
    with z.open(i) as src, open(target,'wb') as out:
     copied=0
     while True:
      chunk=src.read(1024*1024)
      if not chunk: break
      copied+=len(chunk)
      if copied>MAX_SINGLE: raise ValueError('File size limit exceeded during extraction')
      out.write(chunk)
 print('Extracted '+str(len(infos))+' entries to '+str(root))
elif action=='create':
 root=pathlib.Path(source).resolve()
 if not root.is_dir(): raise ValueError('Source folder not found')
 with zipfile.ZipFile(archive,'w',zipfile.ZIP_DEFLATED) as z:
  for f in root.rglob('*'):
   if f.is_file() and not f.is_symlink(): z.write(f,f.relative_to(root).as_posix())
 print('Created archive: '+archive)
else: raise ValueError('Unknown action')"""
        val payload = buildJsonObject { put("action", action); put("archive", archive); if (destination != null) put("destination", destination); if (source != null) put("source", source) }.toString()
        val encoded = android.util.Base64.encodeToString(payload.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        val command = "python3 -c ${py.shellQuote()} ${encoded.shellQuote()}"
        val cwd = defaultCwd.orEmpty()
        val result = workspaceRepository.executeCommand(workspaceId, command, cwd, WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS)
        buildJsonObject { put("exitCode", result.exitCode); put("stdout", result.stdout); put("stderr", result.stderr); put("timedOut", result.timedOut); if (result.truncated) put("truncated", true) }
    },
)

private fun createRuntimeInfoTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    defaultCwd: String?,
) = Tool(
    name = "workspace_runtime_info",
    description = "Read-only compatibility report for installed programming runtimes, compilers, interpreters, package managers and common build tools inside the workspace Linux environment. It does not install or execute project files.",
    parameters = { InputSchema.Obj(properties = buildJsonObject {
        put("path", buildJsonObject { put("type", "string"); put("description", "Absolute workspace path for the runtime report") })
    }) },
    approvalMode = if (needsApproval("workspace_runtime_info")) ToolApprovalMode.RequiresApproval else ToolApprovalMode.Auto,
    execute = {
        val path = it.jsonObject.string("path") ?: defaultCwd?.let { d -> if (d.startsWith("/")) d else "/workspace/$d" } ?: "/workspace"
        require((path == "/workspace" || path.startsWith("/workspace/")) && !path.contains("..")) { "Runtime inspection is limited to /workspace" }
        val py = """import json,shutil,subprocess,os,sys
sys_path=sys.argv[1]
commands=['python3','python','node','npm','npx','bun','deno','ruby','php','perl','lua','luajit','java','javac','kotlin','kotlinc','gradle','mvn','go','rustc','cargo','gcc','g++','clang','cmake','make','dotnet','csc','swift','dart','flutter','R','rscript','sqlite3','git','curl','wget','pip','pip3','uv','poetry','conda','pkg','apt','apt-get','apk','dnf','yum','pacman']
found={}
for c in commands:
 p=shutil.which(c)
 if p:
  try:
   r=subprocess.run([c,'--version'],capture_output=True,text=True,timeout=2)
   v=(r.stdout or r.stderr).splitlines()
   found[c]={'path':p,'version':v[0][:180] if v else 'available'}
  except Exception: found[c]={'path':p,'version':'available (version flag unsupported)'}
print(json.dumps({'path':os.path.abspath(sys_path) if False else sys_path,'available':found,'checked':commands,'note':'Availability is environment-specific; tools can be installed only when supported by the workspace distro and device.'}))"""
        val command = "python3 -c ${py.shellQuote()} ${path.shellQuote()}"
        val result = workspaceRepository.executeCommand(workspaceId, command, defaultCwd.orEmpty(), 30_000L)
        buildJsonObject { put("exitCode", result.exitCode); put("stdout", result.stdout); put("stderr", result.stderr); put("timedOut", result.timedOut) }
    },
)

private fun createProjectInfoTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    defaultCwd: String?,
) = Tool(
    name = "workspace_project_info",
    description = "Read-only project detector. Inspect the workspace directory and report common language/framework manifests, project files, and a bounded file inventory. It does not execute project code.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("path", buildJsonObject { put("type", "string"); put("description", "Absolute workspace directory to inspect (defaults to current workspace folder)") })
        })
    },
    approvalMode = if (needsApproval("workspace_project_info")) ToolApprovalMode.RequiresApproval else ToolApprovalMode.Auto,
    execute = {
        val path = it.jsonObject.string("path") ?: defaultCwd?.let { d -> if (d.startsWith("/")) d else "/workspace/$d" } ?: "/workspace"
        require((path == "/workspace" || path.startsWith("/workspace/")) && !path.contains("..")) { "Project inspection is limited to /workspace" }
        val py = """import os,json,sys
root=os.path.abspath(sys.argv[1]); manifests={'package.json':'JavaScript/TypeScript (Node)','tsconfig.json':'TypeScript','pyproject.toml':'Python','requirements.txt':'Python','Pipfile':'Python','Cargo.toml':'Rust','go.mod':'Go','pom.xml':'Java (Maven)','build.gradle':'Java/Kotlin (Gradle)','build.gradle.kts':'Kotlin/Java (Gradle)','composer.json':'PHP','Gemfile':'Ruby','mix.exs':'Elixir','CMakeLists.txt':'C/C++ (CMake)','Makefile':'Make','pubspec.yaml':'Dart/Flutter','*.sln':'C#/.NET','*.csproj':'C#/.NET','*.swift':'Swift','*.lua':'Lua','Dockerfile':'Container/OCI','docker-compose.yml':'Docker Compose','docker-compose.yaml':'Docker Compose','Makefile':'Make-based project','meson.build':'C/C++ (Meson)','WORKSPACE':'Bazel','WORKSPACE.bazel':'Bazel','BUILD':'Bazel','BUILD.bazel':'Bazel','justfile':'Just','Taskfile.yml':'Task runner','requirements.lock':'Python','uv.lock':'Python (uv)','bun.lockb':'JavaScript (Bun)','bun.lock':'JavaScript (Bun)','deno.json':'JavaScript/TypeScript (Deno)','deno.jsonc':'JavaScript/TypeScript (Deno)','package-lock.json':'JavaScript (npm)','pnpm-lock.yaml':'JavaScript (pnpm)','yarn.lock':'JavaScript (Yarn)','composer.lock':'PHP','Cargo.lock':'Rust','go.sum':'Go','Gemfile.lock':'Ruby','pubspec.lock':'Dart/Flutter','Podfile':'Apple/iOS (CocoaPods)','Package.swift':'Swift','gradlew':'Gradle wrapper','gradlew.bat':'Gradle wrapper','requirements-dev.txt':'Python'}
found=[]; files=[]; count=0
for base,dirs,names in os.walk(root):
 dirs[:]=[d for d in dirs if d not in {'.git','node_modules','.venv','venv','build','dist','target'}]
 for name in names:
  count+=1; rel=os.path.relpath(os.path.join(base,name),root)
  if len(files)<500: files.append(rel)
  if name in manifests or name.endswith(('.sln','.csproj')) or name.endswith(('.swift','.lua')):
   label=manifests.get(name)
   if not label and name.endswith('.sln'): label='C#/.NET'
   if not label and name.endswith('.csproj'): label='C#/.NET'
   if not label and name.endswith('.swift'): label='Swift'
   if not label and name.endswith('.lua'): label='Lua'
   if label and label not in found: found.append(label)
print(json.dumps({'path':root,'detected':found,'fileCount':count,'inventory':files,'inventoryTruncated':count>len(files)}))"""
        val command = "python3 -c ${py.shellQuote()} ${path.shellQuote()}"
        val result = workspaceRepository.executeCommand(workspaceId, command, "", 30_000L)
        buildJsonObject { put("exitCode", result.exitCode); put("stdout", result.stdout); put("stderr", result.stderr); put("timedOut", result.timedOut) }
    },
)

private fun kotlinx.serialization.json.JsonObject.string(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull

private suspend fun WorkspaceRepository.readTextInRootfs(
    workspaceId: String,
    path: String,
): String {
    // `/skills` is an external bind mount, not WorkspaceRepository-managed
    // storage. Read it through the active rootfs so packaged resources work.
    if (path == "/skills" || path.startsWith("/skills/")) {
        val result = executeCommand(
            id = workspaceId,
            command = "cat -- ${path.shellQuote()}",
            timeoutMillis = WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
        )
        if (result.timedOut) error("Read file timed out")
        if (result.exitCode != 0) error(result.stderr.ifBlank { result.stdout }.trim().ifBlank { "Read file failed" })
        if (result.truncated || result.stdout.toByteArray().size > MAX_READ_FILE_BYTES) error("File is too large to read")
        return result.stdout
    }
    val (area, relativePath) = rootfsPathToAreaAndRelative(path)
    val size = fileSize(workspaceId, area, relativePath)
    require(size <= MAX_READ_FILE_BYTES) {
        "File is too large to read"
    }
    val buffer = Buffer()
    exportFile(workspaceId, area, relativePath, buffer.outputStream())
    return buffer.readUtf8()
}

private fun rootfsPathToAreaAndRelative(path: String): Pair<WorkspaceStorageArea, String> {
    val trimmed = path.trimEnd('/')
    return if (trimmed == "/workspace" || trimmed.startsWith("/workspace/")) {
        WorkspaceStorageArea.FILES to trimmed.removePrefix("/workspace").trimStart('/')
    } else {
        WorkspaceStorageArea.LINUX to trimmed.trimStart('/')
    }
}

private suspend fun WorkspaceRepository.writeTextInRootfs(
    workspaceId: String,
    path: String,
    text: String,
    overwrite: Boolean,
): WorkspaceFileEntry {
    require(path != "/skills" && !path.startsWith("/skills/")) { "Skill packages are read-only" }
    val pathArg = path.shellQuote()
    val overwriteInt = if(overwrite) 1 else 0
    val result = runRootfsCommand(
        workspaceId = workspaceId,
        action = "Write file",
        command = """
            if [ -e $pathArg ] && [ $overwriteInt = 0 ]; then
              printf '%s\n' "File already exists" >&2
              exit 1
            fi
            parent=${'$'}(dirname -- $pathArg) || exit 1
            mkdir -p -- "${'$'}parent" || exit 1
            cat > $pathArg || exit 1
            ${statEntryCommand(path)}
        """.trimIndent(),
        stdin = text.toByteArray(Charsets.UTF_8),
    )
    return result.stdout.parseRootfsEntry()
}

private suspend fun WorkspaceRepository.runRootfsCommand(
    workspaceId: String,
    action: String,
    command: String,
    stdin: ByteArray? = null,
): WorkspaceCommandResult {
    val result = executeCommand(
        id = workspaceId,
        command = command,
        timeoutMillis = WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
        stdin = stdin,
    )
    if (result.timedOut) error("$action timed out")
    if (result.exitCode != 0) {
        val message = result.stderr.ifBlank { result.stdout }.trim()
        error(if (message.isBlank()) "$action failed" else message)
    }
    if (result.truncated) error("$action output is too large")
    return result
}

private fun statEntryCommand(path: String): String {
    val pathArg = path.shellQuote()
    return """
        if [ -d $pathArg ]; then entry_type=d; else entry_type=f; fi
        entry_size=${'$'}(stat -c '%s' -- $pathArg) || exit 1
        entry_mtime=${'$'}(stat -c '%Y' -- $pathArg) || exit 1
        printf '%s\0%s\0%s\0%s\0' "${'$'}entry_type" "${'$'}entry_size" "${'$'}entry_mtime" $pathArg
    """.trimIndent()
}

private fun String.parseRootfsEntry(): WorkspaceFileEntry =
    parseRootfsEntries().singleOrNull() ?: error("Invalid metadata")

private fun String.parseRootfsEntries(): List<WorkspaceFileEntry> {
    val fields = split('\u0000').dropLastWhile { it.isEmpty() }
    require(fields.size % 4 == 0)
    return fields.chunked(4).map { chunk ->
        val type = chunk[0]
        val size = chunk[1].toLongOrNull() ?: 0L
        val updatedAt = (chunk[2].toLongOrNull() ?: 0L) * 1_000L
        val path = chunk[3]
        WorkspaceFileEntry(
            path = path,
            name = path.trimEnd('/').substringAfterLast('/').ifBlank { "/" },
            isDirectory = type == "d",
            sizeBytes = size,
            updatedAt = updatedAt,
        )
    }
}

private fun kotlinx.serialization.json.JsonObject.absolutePath(name: String): String {
    val path = string(name)?.replace('\\', '/') ?: error("$name required")
    require(path.startsWith("/"))
    return path
}

private fun String.shellQuote(): String =
    "'" + replace("'", "'\"'\"'") + "'"

private fun JsonObjectBuilder.putPathProperty(required: Boolean) {
    put("path", buildJsonObject {
        put("type", "string")
        put("description", "Absolute path inside Rootfs.")
    })
}

private fun WorkspaceFileEntry.toJson() = buildJsonObject {
    put("path", path)
    put("name", name)
    put("isDirectory", isDirectory)
    put("sizeBytes", sizeBytes)
    put("updatedAt", updatedAt)
}

internal suspend fun WorkspaceRepository.readImageBytesInRootfs(
    workspaceId: String,
    path: String,
): ByteArray {
    if (path == "/skills" || path.startsWith("/skills/")) {
        val result = executeCommand(
            id = workspaceId,
            command = "base64 -w 0 -- ${path.shellQuote()}",
            timeoutMillis = WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
        )
        if (result.timedOut) error("Read image timed out")
        if (result.exitCode != 0) error(result.stderr.ifBlank { result.stdout }.trim().ifBlank { "Read image failed" })
        val clean = result.stdout.filterNot { it.isWhitespace() }
        val bytes = android.util.Base64.decode(clean, android.util.Base64.DEFAULT)
        require(bytes.size <= MAX_IMAGE_FILE_BYTES) { "Image file is too large" }
        return bytes
    }
    val (area, relativePath) = rootfsPathToAreaAndRelative(path)
    val size = fileSize(workspaceId, area, relativePath)
    require(size <= MAX_IMAGE_FILE_BYTES) {
        "Image file is too large (${size / 1024} KB > ${MAX_IMAGE_FILE_BYTES / 1024} KB)"
    }
    val buffer = Buffer()
    exportFile(workspaceId, area, relativePath, buffer.outputStream())
    return buffer.readByteArray()
}

internal fun guessImageMime(path: String): String {
    return when (path.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "ico" -> "image/x-icon"
        else -> "image/jpeg"
    }
}

internal data class PreparedModelImage(
    val dataUrl: String,
    val mimeType: String,
    val width: Int,
    val height: Int,
)

internal fun prepareImageForModelInspection(
    path: String,
    bytes: ByteArray,
    maxDimension: Int = 1280,
    minDimension: Int = 1,
): PreparedModelImage? {
    if (bytes.size < 12) return null
    val lowerPath = path.lowercase()
    if (lowerPath.endsWith(".svg") || lowerPath.endsWith(".ico") || lowerPath.endsWith(".html") || lowerPath.endsWith(".xml")) {
        return null
    }

    // Validate image magic bytes to ensure raster image format (PNG, JPEG, WEBP, GIF, BMP)
    val isPng = bytes.size >= 8 &&
        bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
    val isJpeg = bytes.size >= 3 &&
        bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
    val isWebp = bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() && bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
    val isGif = bytes.size >= 6 &&
        bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte()
    val isBmp = bytes.size >= 2 &&
        bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte()

    if (!isPng && !isJpeg && !isWebp && !isGif && !isBmp) {
        return null
    }

    val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    try {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOptions)
    } catch (e: Throwable) {
        return null
    }
    val origWidth = boundsOptions.outWidth
    val origHeight = boundsOptions.outHeight

    if (origWidth <= 0 || origHeight <= 0) {
        return null
    }
    if (origWidth < minDimension || origHeight < minDimension) {
        return null
    }

    var sampleSize = 1
    while (origWidth / (sampleSize * 2) >= maxDimension || origHeight / (sampleSize * 2) >= maxDimension) {
        sampleSize *= 2
    }

    val decodeOptions = BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val decodedBitmap = try {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
    } catch (e: Throwable) {
        null
    } ?: return null

    val finalBitmap = try {
        val width = decodedBitmap.width
        val height = decodedBitmap.height
        if (width > maxDimension || height > maxDimension) {
            val ratio = minOf(maxDimension.toFloat() / width, maxDimension.toFloat() / height)
            val targetWidth = (width * ratio).toInt().coerceAtLeast(1)
            val targetHeight = (height * ratio).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(decodedBitmap, targetWidth, targetHeight, true)
        } else {
            decodedBitmap
        }
    } catch (e: Throwable) {
        decodedBitmap
    }

    val finalWidth = finalBitmap.width
    val finalHeight = finalBitmap.height
    val hasAlpha = finalBitmap.hasAlpha()
    val format = if (hasAlpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
    val mime = if (hasAlpha) "image/png" else "image/jpeg"
    val quality = if (hasAlpha) 100 else 85

    val out = java.io.ByteArrayOutputStream()
    finalBitmap.compress(format, quality, out)
    if (finalBitmap !== decodedBitmap) {
        finalBitmap.recycle()
    }
    decodedBitmap.recycle()

    val compressedBytes = out.toByteArray()
    if (compressedBytes.isEmpty()) return null
    val base64 = android.util.Base64.encodeToString(compressedBytes, android.util.Base64.NO_WRAP)
    return PreparedModelImage(
        dataUrl = "data:$mime;base64,$base64",
        mimeType = mime,
        width = finalWidth,
        height = finalHeight,
    )
}

