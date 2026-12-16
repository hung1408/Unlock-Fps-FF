package com.unlockfps.ff

object AuthConfig {
    // Hoặc dán URL có dấu ngoặc kép vào đây, hoặc dán trực tiếp URL vào app/src/main/assets/auth_url.txt
    const val AUTH_API_URL = "PASTE_YOUR_GOOGLE_APPS_SCRIPT_URL_HERE"

    // Dán link Facebook / Zalo của bạn (giữ nguyên dấu ngoặc kép "..." hoặc sửa trong assets/contact_fb.txt & contact_zalo.txt)
    const val ADMIN_FACEBOOK_URL = "https://www.facebook.com/PASTE_FACEBOOK_HERE"
    const val ADMIN_ZALO_URL = "https://zalo.me/PASTE_ZALO_HERE"

    // Repo GitHub dùng để kiểm tra phiên bản mới (dạng owner/repo hoặc link https://github.com/owner/repo)
    // Có thể sửa trực tiếp ở đây hoặc trong app/src/main/assets/github_repo.txt
    const val GITHUB_REPO = "hung1408/Unlock-Fps-FF"
}
