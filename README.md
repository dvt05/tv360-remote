# TV360 Remote v2 — Điều khiển Box Viettel TV360 từ xa qua 4G / MQTT

Hệ thống điều khiển Box TV Viettel TV360 từ xa (~100 km, qua **4G/5G/WiFi khác mạng**, **0đ phần cứng**) gồm 2 phần:

- **Phần 1 (`public/` — Web App / PWA Remote):**
  - Mở ngay trên điện thoại (Android & iPhone): https://dvt05.github.io/tv360-remote/
  - Box TV360 Giả lập để test nhanh: https://dvt05.github.io/tv360-remote/simulator.html
- **Phần 2 (`android-bridge/` — App Cầu Nối `TV360-Bridge.apk` v2.0.0 cài lên Box Viettel):**
  - Tải file `.apk` build sẵn tự động trên GitHub Releases:
    https://github.com/dvt05/tv360-remote/releases/latest/download/TV360-Bridge.apk

---

## Hướng dẫn cài đặt 1 lần trên Box Viettel TV360 (~3–4 phút)

> **Không cần bật Tùy chọn nhà phát triển hay Gỡ lỗi USB / ADB!** Toàn bộ ghép nối và điều khiển từ xa chạy qua **Android TV Remote v2** (tự kết nối lại sau mất điện) + **HMAC-SHA256 Protocol v2**.

### Bước 1: Tải & cài `TV360-Bridge.apk` lên Box Viettel
Chọn 1 trong 3 cách tiện nhất:
- **Cách 1 (Send Files to TV — khuyên dùng):** Tải file `TV360-Bridge.apk` về điện thoại rồi gửi sang Box qua app **Send Files to TV** (cài từ CH Play trên cả điện thoại và Box), sau đó bấm mở file vừa nhận để cài.
- **Cách 2 (Downloader trên CH Play của Box):** Cài app **Downloader by AFTVnews** trên TV, nhập đường link:
  `https://github.com/dvt05/tv360-remote/releases/latest/download/TV360-Bridge.apk`
  rồi bấm **Go → Cài đặt (Install)**.
- **Cách 3 (USB):** Chép `TV360-Bridge.apk` vào USB, cắm vào Box và mở bằng trình quản lý tệp để cài.

### Bước 2: Mở app trên TV → Quét Mã QR bằng điện thoại để kết nối ngay
1. Mở app **TV360 Bridge** trên Box Viettel — dịch vụ cầu nối tự chạy ngay, hiển thị **Mã phòng**, **PIN** và **Mã QR** to ở góc phải màn hình TV *(muốn đổi mã dễ nhớ có thể bấm **Tạo mã ngắn** trên TV)*.
2. Mở camera điện thoại (hoặc trình quét QR) quét **Mã QR** trên TV → điện thoại mở thẳng https://dvt05.github.io/tv360-remote/ đã **điền sẵn Mã phòng & PIN** (không cần gõ tay).
   - *Lưu ý:* Nếu bạn dùng Broker riêng có mật khẩu, mã QR chủ động **không nhúng mật khẩu** để bảo mật — hãy bấm **Cài đặt (⚙)** trên điện thoại để nhập mật khẩu Broker rồi bấm **Lưu & Kết nối lại**.
3. Chờ vài giây thấy thanh trạng thái hiện **Box Online**. Bạn nên ghim trang này ra màn hình chính điện thoại (*Thêm vào Màn hình chính / Add to Home Screen*) để dùng như app.

### Bước 3: Bấm Ghép Remote v2 ngay trên điện thoại → Nhập 6 ký tự hiện trên TV
1. Khi **Box Online**, trên đầu màn hình điện thoại tự hiện thẻ **Ghép Remote v2 (Bất tử sau mất điện)** → bấm **Ghép Remote v2**.
2. Trên màn hình TV sẽ bật hộp thoại hiển thị **mã ghép 6 ký tự** (gồm `0–9`, `A–F`, VD: `A1B2C3`).
3. Nhập đúng 6 ký tự đó vào ô trên điện thoại rồi bấm **Xác nhận** *(cũng có thể bấm nút **Ghép Remote v2 (Bất tử sau mất điện)** trực tiếp trên TV nếu đứng cạnh Box)*.
4. Khi trên TV báo `Remote v2 (6466): Đã kết nối ✅`, Box đã ghép xong vĩnh viễn — **tự động kết nối lại sau mỗi lần mất điện hoặc khởi động lại Box** mà không cần ADB.

### Bước 4: Bấm Tắt tiết kiệm pin + Bật Trợ năng dự phòng trên TV
Trên màn hình **TV360 Bridge** của Box, bấm lần lượt 2 nút:
1. **Tắt tiết kiệm pin (24/7)** → chọn **Cho phép / Không tối ưu hóa** để Android TV không tự tắt ứng dụng chạy ngầm.
2. **Bật Trợ năng dự phòng** → bật **TV360 Bridge** trong mục *Hỗ trợ tiếp cận (Accessibility)* để:
   - Điện thoại xem được **TV đang ở app/màn hình nào** (`📺 Đang hiện: ...`).
   - Có thêm lớp dự phòng mở app/YouTube và điều khiển phím `Home` / `Quay lại` luôn thông suốt.

> Xong! Bạn có thể tắt WiFi trên điện thoại, chuyển sang **4G/5G** và điều khiển thử Box ở nhà từ bất cứ đâu.

---

## Mẹo tối ưu cho khoảng cách 100 km & YouTube 1 chạm

- **Bật HDMI-CEC trên TV & Box Viettel:** Vào cài đặt trên cả TV và Box bật **HDMI-CEC** (trên TV có thể gọi là *Anynet+*, *BRAVIA Sync*, *Simplink*, *T-Link*…) để khi bấm nút **Nguồn / Mở màn** trên điện thoại, Box tự đánh thức luôn màn hình TV.
- **Khuyên dùng HiveMQ Cloud Free (Broker riêng):** Broker công cộng mặc định (`wss://broker.emqx.io:8084/mqtt`) tiện test nhanh nhưng có thể nghẽn vào giờ cao điểm. Để đường truyền từ xa 100 km ổn định 24/7 và bảo mật tuyệt đối, nên tạo 1 cluster miễn phí tại **HiveMQ Cloud** (URL dạng `wss://...hivemq.cloud:8884/mqtt`, Username & Password riêng) rồi nhập vào cả app **TV360 Bridge** trên Box lẫn mục **Cài đặt (⚙) → Máy chủ MQTT Cloud → Broker Riêng** trên điện thoại.
- **Tính năng YouTube 1 chạm:** Trong tab **YouTube** trên điện thoại, bạn có thể dán link video (`watch?v=`, `youtu.be/`, `/live/`, `/shorts/`, `playlist?list=`), link kênh livestream (`https://www.youtube.com/@vtv24/live`), hoặc gõ từ khóa tiếng Việt có dấu (VD: `Thời sự VTV1 hôm nay`, `Nhạc Bolero xưa`) rồi bấm **Phát ngay**. Khi bật **Tự phát video đầu tiên**, Box tự tìm video/luồng trực tiếp phù hợp và phát thẳng toàn màn hình trên YouTube TV; bạn cũng có thể cấu hình sẵn các nút **YouTube yêu thích (1 chạm)** trong **Cài đặt (⚙)** để người lớn tuổi bấm 1 cái là xem.
- **Chuyển kênh TV360:** Tab **Phím số** mặc định bật **Tự mở TV360 trước khi bấm số** và tắt **Tự bấm OK sau khi nhập số kênh** (chỉ bật trong **Cài đặt (⚙)** nếu Box yêu cầu bấm OK để xác nhận kênh).

---

## Cấu hình Release Keystore cố định trên GitHub Secrets

Khi tự build APK qua GitHub Actions, bạn nên cấu hình **4 GitHub Secrets** để CI ký bản **Release APK** bằng cùng một chữ ký cố định — giúp các lần cập nhật sau **cài đè trực tiếp** lên Box mà không cần gỡ app cũ hay ghép nối lại. *(Nếu chưa cấu hình đủ 4 Secrets, workflow sẽ tự động fallback build bản **Debug APK** kèm cảnh báo).*

Chạy 2 lệnh sau trên máy của bạn (giữ file `tv360-release.jks` ở nơi an toàn, **không commit lên Git**):

```bash
keytool -genkeypair -v -keystore tv360-release.jks -alias tv360 -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=TV360 Bridge"
base64 -w 0 tv360-release.jks
```
*(Trên macOS, thay lệnh thứ 2 bằng `base64 -i tv360-release.jks | tr -d '\n'`.)*

Vào **GitHub Repository → Settings → Secrets and variables → Actions → New repository secret** và thêm đủ 4 Secrets:
- `KEYSTORE_BASE64`: chuỗi Base64 vừa xuất ở lệnh 2
- `KEYSTORE_PASSWORD`: mật khẩu keystore bạn đã nhập ở lệnh 1
- `KEY_ALIAS`: `tv360`
- `KEY_PASSWORD`: mật khẩu key alias (nếu nhấn Enter dùng chung mật khẩu keystore thì điền giống `KEYSTORE_PASSWORD`)

---

## Chạy thử Web App & Kiểm thử tại máy (Development)

```bash
# Chạy unit test Protocol v2 (Node.js)
npm test

# Chạy Web Remote & Simulator tại máy
node server.mjs
```

Mở `http://127.0.0.1:8787` (hoặc `http://127.0.0.1:8787/simulator.html` cho Box TV360 Giả lập) trên trình duyệt.
