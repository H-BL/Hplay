# 项目记忆同步副本

本目录是 xcertplay(Hplay) 工作区 AI 记忆文件的快照，随源码同步到 hplayd 仓库，
方便在另一台电脑继续开发时参考。

- `MEMORY.md`：项目长期笔记（约定/决策/架构）
- `YYYY-MM-DD.md`：每日工作日志

## 在另一台电脑上恢复为"活"记忆
把本目录内容复制回记忆系统的对应工作区目录（路径按新机器的工作区名而定），例如：
```
cp project-memory/*.md ~/.dsh/memory/workspaces/<新工作区名>/
```
（工作区名通常由项目绝对路径转换而来；不确定时先看 `~/.dsh/memory/workspaces/` 下已有目录。）
