package com.Johnny.wcx.constants

/**
 * 本修复版（WCX v350 补丁版）的 GitHub 仓库配置。
 *
 * 上传到 GitHub 前，把 [OWNER_REPO] 替换为真实的 “用户名/仓库名”，
 * 例如 `zhangsan/wcx-fixed`。替换后，应用内「检查更新」、更新失败时的
 * “前往 GitHub Releases” 等通道都会指向本仓库。
 *
 * 注意：本文件只负责“更新通道 / 发布页”地址；关于页、首页、MCP 服务器
 * 自报的上游源码地址（Johnny520/wcx）属于作者归属信息，默认保留，
 * 如需一并改为本仓库，可在上传前全局替换 `Johnny520/wcx`。
 */
object RepoConfig {
    /** GitHub 仓库 slug：`owner/repo`。上传前必须替换为真实值。 */
    const val OWNER_REPO = "YOUR_GITHUB_USER/wcx-fixed"

    /** 仓库主页。 */
    const val REPO_URL = "https://github.com/$OWNER_REPO"

    /** Releases 列表页（更新失败兜底入口）。 */
    const val RELEASES_URL = "$REPO_URL/releases"

    /** 最新 Release 的 GitHub API 地址。 */
    const val API_LATEST = "https://api.github.com/repos/$OWNER_REPO/releases/latest"

    /** 最近 Release 列表的 GitHub API 地址。 */
    const val API_RELEASES = "https://api.github.com/repos/$OWNER_REPO/releases?per_page=20"
}
