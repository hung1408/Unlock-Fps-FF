# Unlock Fps FreeFire (Android APK)

Ứng dụng Android hỗ trợ **Unlock 120FPS / 144FPS Free Fire VN** trực tiếp trên điện thoại Xiaomi:
- **Có bật Shizuku**: Tự động chép ZIP vào `/sdcard/MIUI/backup/AllBackup`, quét `descript.xml`, tự mở app Sao lưu & Khôi phục, tự nhận diện qua ML Kit OCR + bấm Khôi phục, xóa âm thầm file vừa chép và tự thoát app Khôi phục.
- **Chưa bật Shizuku**: Chép file ZIP vào `AllBackup` (giữ thời gian gốc) và mở thẳng app Sao lưu Xiaomi để bạn bấm Khôi phục.

## Cách tự build ra file `.apk` bằng GitHub Actions (không cần cài Android Studio)
1. **(Tùy chọn)** Nếu muốn nhúng sẵn 2 file ZIP vào APK, chép `FF_120fps.zip` và `FF_144fps.zip` (hoặc `120fps.zip` / `144fps.zip`) vào thư mục `app/src/main/assets/`. *(Nếu không chép sẵn, lần đầu bấm **Chạy** trên điện thoại app sẽ cho chọn 2 file ZIP trực tiếp từ bộ nhớ máy.)*
2. Tạo 1 repository mới trên GitHub và đẩy toàn bộ thư mục này lên nhánh `main` (hoặc `master`).
3. Vào tab **Actions** trên GitHub → chọn workflow **Build Unlock Fps FreeFire APK** (tự động chạy khi push, hoặc bấm **Run workflow**).
4. Khi chạy xong (khoảng 1-2 phút), kéo xuống mục **Artifacts** và tải **`Unlock_Fps_FF_APK`** → giải nén lấy **`Unlock_Fps_FF.apk`** để cài lên điện thoại.
