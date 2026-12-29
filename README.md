# sc — 轻量 skill 更新工具

单个 bash 脚本。读取 `config.toml`，把 `skills/` 目录与配置对齐：从 Git 拉取 skill、应用 frontmatter 开关、删除 skills/ 中不在配置里的目录。`config.toml` 是唯一 source，`skills/` 只是它的投影。仅此而已，无需安装。

## 依赖

- `bash`（3.2+）
- [`yq`](https://github.com/mikefarah/yq)（Go 版，能读 TOML）
- `git`

## 用法

```bash
./sc check     # 校验配置，一次性输出全部错误；有错退出码 1
./sc dry-run   # 打印 sync 会做什么，不写入任何文件
./sc sync      # 执行对齐
```

退出码：`0` 成功，`1` 有错误，`2` 用法错误。

根目录默认 `~/.agents`，可用环境变量 `SKILLCTL_HOME` 覆盖。可选：把 `sc` 软链到 PATH 目录，在任意位置运行。

## config.toml

每个 `[[skills]]` 条目声明 `skills/` 中的一个 skill：

```toml
[[skills]]
name = "archify"                                # 必填；skills/ 下的目录名
repo = "https://github.com/tt-a1i/archify.git"  # 必填；Git URL、"local" 或 "skip"
path = "archify"                                # 可选；要安装的子目录（省略则整库）
disable-model-invocation = true                 # 可选；写入已安装的 SKILL.md
```

`repo` 三种取值：

- **Git URL** — 浅克隆 + 稀疏检出 `path`（省略 `path` 则整库），安装到 `skills/<name>/`。
- **`local`** — skill 已在 `skills/<name>/`，sc 只在原地应用 `disable-model-invocation`；目录必须存在，否则报错。
- **`skip`** — sc 零动作（例如由其他工具自行安装管理的 skill）。

`disable-model-invocation` 是 sc 唯一改动的 frontmatter 键；省略则保留 SKILL.md 原值。字段只通过配置文件修改，不直接编辑安装副本。

## 工作原理

Git 来源走浅克隆（`--depth=1 --filter=blob:none`）+ cone 模式稀疏检出，只取所需路径，拷贝到 `skills/<name>/` 后丢弃克隆——安装结果是普通目录，不含 `.git`。

`config.toml` 是唯一真相：`sync` 会删除 `skills/` 中任何未出现在配置里的目录（包括手动添加的），所以移除一个条目即等于删除它的目录。`local` 与 `skip` 条目仍在配置中，其目录得以保留。

`sync` 后在 Pi 执行 `/reload` 刷新 skill。

## 与 Git 的关系

`skills/` 内容默认被 `.gitignore` 忽略，下载的 skill 不入库；`config.toml` 与 `sc` 本身入库。取消忽略与否由你手动决定，sc 不改写 `.gitignore`。