# Thiết kế hệ thống: TV360 Remote v2 — Điều khiển Box Viettel TV360 từ xa 100 km

**Ngày:** 2026-12-08  
**Repo:** `dvt05/tv360-remote` (`public/` PWA + `android-bridge/` Android TV APK)  
**Trạng thái:** Sẵn sàng phê duyệt (đã hoàn tất rà soát kỹ thuật độc lập)

---

## 1. Mục tiêu & Lý do (Intent & Why)

Điều khiển **Box Viettel TV360 chạy Android TV chính chủ (có CH Play)** đặt tại nhà cách **~100 km** để hỗ trợ người lớn tuổi **mở YouTube** (video, livestream, chương trình yêu thích) và **chuyển kênh TV360** từ điện thoại qua 4G/5G/WiFi.

Vì người dùng **chưa cài bản v1 lên Box ở quê** (sẽ cài mới hoàn toàn bản v2 trong lần về nhà tới) và sau đó chỉ thao tác từ xa 100 km, hệ thống phải đạt 4 trụ cột:
1. **Bất tử sau mất điện / khởi động lại Box** mà không phụ thuộc ADB TCP 5555.
2. **Mở YouTube phát thẳng 1 chạm không cần bấm mù**, kể cả với kênh livestream (như VTV24) hay từ khóa tìm kiếm tiếng Việt có dấu.
3. **Nắm được TV đang ở đâu** (tên App + ngữ cảnh màn hình/video đang phát) mà không phải đoán mù.
4. **Bảo mật sạch hoàn toàn ngay từ v2** (HMAC-SHA256 toàn bộ payload + chống replay, không giữ giao thức v1 yếu) và vá toàn bộ lỗi nền hiện có.

---

## 2. Goals, Non-Goals & Anti-Goals

### Goals (Phải đạt)
- **G1 — Động cơ điều khiển 4 tầng (ưu tiên không cần ADB):**
  - *Mở App & YouTube Deep Link:* **Android TV Remote v2 (`RemoteAppLinkLaunchRequest`)** → **`TvAccessibilityService.startActivity`** (được Android miễn trừ chặn Background Activity Launch — BAL) → **ADB `am start` / `monkey`** → **`context.startActivity`** dự phòng.
  - *Phím điều khiển (D-Pad, OK, Số 0–9, Kênh, Nguồn, Media, Back, Home):* **Android TV Remote Protocol v2 (`6466/6467`)** → **ADB `127.0.0.1:5555`** → **Accessibility Service** → **Android Native API** (`AudioManager`, `PowerManager`).
- **G2 — YouTube 1 chạm tự phát thẳng (On-Box Resolver):**
  - Dán link YouTube (`watch?v=`, `youtu.be/`, `/live/<id>`, `/shorts/<id>`, `playlist?list=`, `@handle/live`) hoặc gõ từ khóa tiếng Việt có dấu trên Web Remote.
  - Bộ phân giải chạy ngay trên Box (`YouTubeResolver.kt` dùng OkHttp — không bị chặn CORS như trình duyệt) tự chuyển `@handle/live` (livestream đang phát) hoặc từ khóa tìm kiếm sang `watch?v=<videoId>` + tiêu đề video thật để **phát thẳng toàn màn hình ngay lập tức** (có tùy chọn chỉ mở trang tìm kiếm; lỗi mạng tự lùi về mở trang tìm kiếm/kênh trên YouTube TV).
  - Danh sách **Nút YouTube yêu thích 1 chạm** chỉnh sửa được trong Cài đặt Web Remote (kèm preset mẫu phù hợp người lớn tuổi).
- **G3 — Chuyển kênh TV360 an toàn, không bấm nhầm:**
  - Tùy chọn tự đảm bảo đang ở TV360 (`ensureApp`, mặc định bật: mở TV360 hoặc gửi `KEYCODE_TV` rồi chờ `1200ms`) trước khi gửi từng phím số có khoảng trễ `250ms`/phím.
  - Tùy chọn `confirmOk` (gửi thêm `DPAD_CENTER (23)` sau các phím số) mặc định **TẮT** để tránh bấm nhầm banner nếu TV360 đang ở màn hình Menu chính; người dùng bật được trong Cài đặt nếu thử trên Box thấy cần bấm OK.
- **G4 — Tự sống lại 24/7 sau mất điện / mất mạng:**
  - Lưu toàn bộ cấu hình & chứng chỉ TLS Remote v2 trong **Device Protected Storage** để `BootReceiver` (`directBootAware="true"`) không bao giờ crash khi Box vừa có điện lại.
  - Tích hợp nút xin tắt tối ưu pin (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`) và dùng FGS `specialUse` (tương thích Android 8–15+, không bị giới hạn 6 giờ/ngày như `dataSync`).
- **G5 — Ngữ cảnh màn hình TV (Best-Effort tin cậy):**
  - `TvAccessibilityService` đọc tên app foreground + tiêu đề text trên giao diện Android TV native (Launcher, TV360, Settings), lọc bỏ ô mật khẩu (`isPassword`).
  - Với YouTube TV (render bằng Cobalt `SurfaceView` nên Accessibility thường không đọc được text khi đang phát toàn màn hình): tự động lưu & hiển thị tiêu đề video đã phát từ `YouTubeResolver` / lệnh `YOUTUBE`, kết hợp đọc cơ hội từ `dumpsys media_session` nếu ADB đang nối.
- **G6 — Bảo mật MQTT Protocol v2 sạch & Vá toàn bộ lỗi nền:**
  - Hard cutover sạch sang **Protocol v2** (không giữ chữ ký yếu v1): **HMAC-SHA256 toàn bộ canonical payload** (key = `roomId:pin`), bắt buộc PIN ≥ 4 ký tự, cửa sổ 120s + bộ đệm chống replay `seenIds`.
  - Vá toàn bộ lỗi đã audit: đường dẫn `dd552xx3-hub` → `dvt05`, thread-safety (`BridgeStateStore`), `MqttWsClient.shutdown()`, hàng đợi lệnh FIFO, VarInt malformed guard, `escapeHtml`, `sw.js`, `server.mjs`, `allowBackup="false"`, hỗ trợ Release Keystore cố định qua GitHub Secrets.

### Non-Goals
- Không làm chụp ảnh / stream video màn hình TV (`MediaProjection` hay `screencap`).
- Không hỗ trợ TV non-Android (Samsung Tizen, LG webOS).
- Không triển khai truyền âm thanh micro (Voice PCM) qua Remote v2.
- Không giữ tương thích ngược cho `TV360-Bridge` v1 cũ (vì người dùng cài mới hoàn toàn bản v2 lên Box ở quê).

### Anti-Goals
- **Không bật `Feature.IME` mặc định** trên Remote v2 để tránh làm ẩn bàn phím ảo trên TV khi người ở nhà tự dùng remote vật lý.
- **Không để tính năng cốt lõi phụ thuộc ADB 5555** (mất điện là chết từ xa).
- **Không báo `ok = true` giả** khi Android chặn Background Activity Launch.
- **Không để link chia sẻ mặc định lộ mật khẩu Broker riêng.**

---

## 3. Các hướng tiếp cận đã cân nhắc (Approaches)

| Hướng | Tóm tắt | Đánh đổi | Kết quả |
| :--- | :--- | :--- | :--- |
| **Hướng 1 — Động cơ 4 tầng ưu tiên Android TV Remote v2 + YouTube Resolver** | Tích hợp trực tiếp Android TV Remote Protocol v2 (`6466/6467`) + YouTube Deep Link & On-Box Resolver vượt BAL + Accessibility đọc ngữ cảnh + ADB dự phòng + HMAC-SHA256 v2 | Thêm module TLS/X.509/Protobuf (~500 dòng Kotlin) + cần 1 lần ghép mã 6 ký tự trên TV (nhập được từ điện thoại). Đổi lại **bất tử sau mất điện** ở xa 100 km. | **Đã chọn** |
| **Hướng 2 — Chỉ YouTube Deep Link + Trợ năng + ADB 5555** | Không tích hợp Remote v2 | Code gọn hơn nhưng mất điện làm tắt ADB 5555 → mất toàn bộ D-Pad & bấm số kênh từ xa. | Loại |
| **Hướng 3 — Hướng 1 + Chụp ảnh màn hình TV** | Thêm gửi ảnh màn hình qua MQTT | `MediaProjection` bắt bấm xác nhận lại sau reboot, `screencap` lệ thuộc ADB, tải ảnh dễ chạm giới hạn broker free. | Loại (để mở rộng sau) |

---

## 4. Ràng buộc kỹ thuật (Constraints)

- **Web Remote (`public/`):** Giữ **0 npm dependencies**, Vanilla ES Modules, chạy mượt trên GitHub Pages (`https://dvt05.github.io/tv360-remote/`) và HTTP LAN (HMAC-SHA256 viết thuần JS dựa trên `sha256Hex` sẵn có, không phụ thuộc `crypto.subtle`).
- **Android Bridge (`android-bridge/`):** Kotlin, Gradle 8.9, AGP 8.6.1, `minSdk 26`, `targetSdk 34`. Dùng **Protobuf wire codec thuần Kotlin** (~150 dòng) + **DER X.509v3 self-signed cert builder thuần Kotlin/Java** (~130 dòng) bằng `KeyPairGenerator("RSA", 2048)` & `Signature("SHA256withRSA")` → không kéo thêm BouncyCastle hay plugin protobuf nặng, giữ APK < 5 MB.

---

## 5. Thiết kế chi tiết các phân hệ

### 5.1. Giao thức MQTT & Bảo mật (`Protocol v2`)

**Topics:** `tv360/v1/<roomId>/{cmd,state,ack}` (giữ prefix gọn quen thuộc, định danh phiên bản bằng `"v": 2` trong payload JSON).

**Cấu trúc gói lệnh `cmd` (Remote → Box):**
```json
{
  "v": 2,
  "id": "m8x3k9-a1b2c",
  "ts": 1765180000000,
  "type": "YOUTUBE",
  "input": "https://www.youtube.com/@vtv24/live",
  "mode": "autoplay",
  "title": "VTV24 Trực tiếp",
  "sig": "<32 hex chars of HMAC-SHA256>"
}
```

**Chữ ký HMAC-SHA256 khớp byte-for-byte giữa JS & Kotlin:**
- Chuỗi canonical: `v2|${id}|${ts}|${type}|${canonicalArgs}`
- `canonicalArgs` bao phủ toàn bộ tham số thực thi:
  - `PING`: `""`
  - `KEY`: `${key}|${keycode}`
  - `CHANNEL`: `${number}|${ensureApp ? 1 : 0}|${confirmOk ? 1 : 0}`
  - `APP`: `${packageName}|${(fallbackPackages || []).join(',')}`
  - `YOUTUBE`: `${input}|${mode}` (`mode`: `"autoplay"` hoặc `"browse"`)
  - `TEXT`: `${text}|${submit ? 1 : 0}`
  - `PAIR_TV_START`: `""`
  - `PAIR_TV_FINISH`: `${code}`
  - `PAIR_TV_CANCEL`: `""`
- Công thức: `HMAC-SHA256(key = UTF8(roomId + ":" + pin), msg = UTF8(canonical)).slice(0, 32)` (128-bit MAC).
- **Quy tắc bảo vệ:**
  - Từ chối ngay nếu `v !== 2` (trả `ack` ghi rõ `"Phiên bản giao thức không khớp, hãy tải lại Web Remote"`).
  - Bắt buộc `pin.trim().length >= 4` ở cả 2 đầu.
  - Chống replay: `|now - ts| <= 120_000 ms` + bảng `seenIds` (tối đa 200 lệnh / TTL 180s).
  - So sánh chữ ký bằng `MessageDigest.isEqual` (constant-time) phía Android.
- **Chia sẻ link (`#cfg=...`):** Mặc định **loại bỏ `password` của Broker riêng** khỏi link chia sẻ; chỉ nhúng khi người dùng chủ động tích *"Bao gồm mật khẩu Broker riêng"*.

**Gói trạng thái `state` (Box → Remote, retain=true + LWT):**
```json
{
  "online": true,
  "power": true,
  "volume": 60,
  "muted": false,
  "currentApp": "YouTube",
  "currentPackage": "com.google.android.youtube.tv",
  "screenTitle": "VTV24 Trực tiếp",
  "channelNumber": "1",
  "channelName": "VTV1",
  "engine": "atv_remote_v2",
  "engines": {
    "remoteV2": "connected",
    "adb": false,
    "accessibility": true,
    "batteryUnrestricted": true
  },
  "pairingState": "paired",
  "model": "Viettel TV360",
  "appVersion": "2.0.0",
  "updatedAt": 1765180000000
}
```
Giá trị `pairingState`: `"unpaired" | "awaiting_code" | "paired" | "unavailable"`.

---

### 5.2. Android TV Remote Protocol v2 Engine (`com.tv360.bridge.atvremote`)

1. **`TvCertStore.kt`** (lưu trong Device Protected Storage):
   - Tự sinh RSA-2048 + X.509v3 self-signed certificate (`CN=TV360 Bridge`, 20 năm, `SHA256withRSA`) bằng DER encoder thuần Kotlin.
   - Lưu `atv_client.key` (PKCS#8 DER), `atv_client.crt` (X.509 DER), cờ `atv_paired` trong Device Protected Storage.
   - Tạo `SSLContext` TLSv1.2+ hỗ trợ mutual TLS tới dịch vụ cục bộ của Box.
2. **`ProtoWire.kt`** (Protobuf wire codec thuần Kotlin):
   - Length-delimited varint framing (giới hạn frame tối đa 64 KB chống corrupt/OOM).
   - Encode/decode các message cần thiết của `polo.proto` (cổng `6467`) và `remotemessage.proto` (cổng `6466`).
3. **`AndroidTvRemoteClient.kt`**:
   - **Tự dò host nội bộ:** Thử `127.0.0.1` trước, nếu bị từ chối thì thử IPv4 LAN nội bộ của chính Box (`NetworkInterface`).
   - **Pairing (`6467`):** `PairingRequest("atvremote", "TV360 Bridge")` → `Options(HEX, 6, INPUT)` → `Configuration(HEX, 6, INPUT)` → khi nhận `ConfigurationAck` đặt `pairingState = "awaiting_code"` và publish `state` ngay để Web Remote hiện ô nhập mã 6 ký tự. Khi nhận `PAIR_TV_FINISH(code)`: xác minh `SHA256(cMod || cExp || sMod || sExp || hexBytes(code[2..6]))` (unsigned big-endian bytes, đã cắt dấu `0x00` của `BigInteger`) khớp byte đầu `code[0..2]` rồi gửi `Secret` → chờ `SecretAck` → lưu `paired = true`, đóng `6467` và nối ngay `6466`.
   - **Remote Session (`6466`):** Tự động nối khi `paired == true`, backoff `2s → 30s` + reconnect tức thì khi `NetworkCallback` báo mạng trở lại.
     - Bắt tay `RemoteConfigure` với `code1 = supportedFeatures & 0x263` (`PING | KEY | POWER | VOLUME | APP_LINK`, **KHÔNG bật `IME`**).
     - Tự trả lời `RemoteSetActive` & `RemotePingRequest` → `RemotePingResponse`.
     - Đọc trạng thái `RemoteStart` (`isOn`) và `RemoteSetVolumeLevel`.
     - Cung cấp `sendKey(keycode)` và `launchAppLink(url)`.
     - Nếu TV từ chối cert (TLS auth failure do reset dữ liệu hệ thống), chuyển `pairingState = "unpaired"` để báo rõ trên UI.

---

### 5.3. YouTube Resolver & Thực thi lệnh 4 tầng (`YouTubeResolver.kt`, `CommandExecutor.kt`)

1. **`YouTubeResolver.kt` (chạy trên Box bằng OkHttp, timeout 6s):**
   - **Đầu vào hợp lệ:**
     - Link video trực tiếp (`youtube.com/watch?v=<id>`, `youtu.be/<id>`, `/live/<id>`, `/shorts/<id>`) → chuẩn hóa thành `https://www.youtube.com/watch?v=<id>` (trả kết quả ngay, không cần HTTP request).
     - Link playlist (`playlist?list=<id>`) → giữ nguyên link playlist chuẩn hóa để YouTube TV mở danh sách phát.
     - Link kênh live (`youtube.com/@<handle>/live`, `youtube.com/channel/<id>/live`, hoặc `@<handle>` khi `mode == "autoplay"`): gửi HTTP GET nhẹ (User-Agent desktop, timeout 6s) tìm canonical `<link rel="canonical" href="https://www.youtube.com/watch?v=...">` hoặc `"videoId":"..."` đang live + `<title>` → trả về `watch?v=<id>` để **phát thẳng toàn màn hình**! Nếu kênh đang không live hoặc lỗi mạng → lùi về mở trang kênh trên YouTube TV.
     - Từ khóa tìm kiếm (chữ tiếng Việt có dấu):
       - Nếu `mode == "autoplay"`: truy vấn `https://www.youtube.com/results?search_query=<encoded>` bằng OkHttp, trích cặp `videoId` + `title` đầu tiên trong `ytInitialData` → trả `https://www.youtube.com/watch?v=<id>` để phát thẳng; nếu không trích được thì tự lùi về mở trang `results?search_query=<encoded>`.
       - Nếu `mode == "browse"`: trả thẳng `https://www.youtube.com/results?search_query=<encoded>`.
   - **An toàn URL:** Chỉ cho phép scheme `https://` với host thuộc whitelist `youtube.com` / `youtu.be` / `m.youtube.com` / `music.youtube.com`.

2. **Hàng đợi lệnh tuần tự FIFO (`BridgeForegroundService.kt`):**
   - Lệnh MQTT đẩy vào `Channel<IncomingCmd>(32)` do **1 worker coroutine duy nhất** xử lý tuần tự (riêng `PAIR_TV_*` chạy luồng độc lập để không kẹt lệnh thường).

3. **Thứ tự 4 tầng & vượt chặn BAL (`CommandExecutor.kt`):**
   - **`YOUTUBE`:** Đánh thức màn hình nếu đang ngủ → **1. Remote v2 `launchAppLink(resolvedUrl)`** → **2. `TvAccessibilityService.startActivity(viewIntent)`** (package `com.google.android.youtube.tv`, fallback `com.google.android.youtube`) → **3. ADB `am start -a android.intent.action.VIEW -d ...`** → **4. `context.startActivity`** (báo cảnh báo rõ trong `ack.detail` nếu không có Remote v2/Trợ năng). Cập nhật `lastYouTubeTitle`.
   - **`APP`:** **1. `TvAccessibilityService.startActivity(launchIntent)`** → **2. `context.startActivity(launchIntent)`** → **3. ADB `monkey`**.
   - **`KEY`:** **1. Remote v2 `sendKey`** → **2. ADB `input keyevent`** → **3. Accessibility (`HOME`, `BACK`, `LOCK_SCREEN`)** → **4. `AudioManager` / `WakeLock`**.
   - **`CHANNEL`:** Nếu `ensureApp == true` và app foreground không chứa `"tv360"` → gửi `KEYCODE_TV (170)` (hoặc mở `com.viettel.tv360.tv`) rồi chờ `1200ms` → gửi lần lượt từng phím số `DIGIT_0..9` cách nhau `250ms` (qua Remote v2 ưu tiên, ADB dự phòng) → chỉ gửi thêm `DPAD_CENTER (23)` nếu `confirmOk == true`.
   - **`TEXT`:** Nếu gửi qua ADB, chuẩn hóa tiếng Việt có dấu sang không dấu (ASCII) & escape ký tự đặc biệt (`%`, `'`) tránh rớt chữ.

---

### 5.4. Ngữ cảnh màn hình TV (`TvAccessibilityService.kt`)

- `accessibility_service_config.xml`: bật `typeWindowStateChanged|typeWindowContentChanged`, `canRetrieveWindowContent="true"`, `notificationTimeout="400"`.
- Debounce `500ms`, duyệt tối đa 25 node đầu của `rootInActiveWindow`, bỏ qua `isPassword == true`, ưu tiên text đang `isFocused`/`isSelected` hoặc tiêu đề chính (≤ 80 ký tự).
- Khi đang ở YouTube TV mà Accessibility không đọc được text (do Cobalt `SurfaceView`), fallback sang `lastYouTubeTitle` đã biết (và nếu ADB đang nối, có thể đọc cơ hội từ `dumpsys media_session`).
- Rate-limit publish `state` tối thiểu `1500ms`/lần khi app/tiêu đề thay đổi; tự cập nhật lại `engineSummary` ngay khi bật/tắt Trợ năng.

---

### 5.5. Bền bỉ 24/7, Vá lỗi nền & CI Release Signing

- **Direct Boot & Device Protected Storage:** `BridgeConfig` + `TvCertStore` dùng `context.createDeviceProtectedStorageContext()`. Khi nâng cấp từ bản cũ (nếu có dữ liệu ở CE storage), tự migrate 1 lần lúc đã unlock; nếu PIN cũ rỗng thì tự sinh PIN 6 số mới.
- **Chống giết nền:** `foregroundServiceType="specialUse"` kèm `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="mqtt_tv_remote_bridge"/>`; thêm nút xin `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` trên `MainActivity`.
- **Sửa bug kỹ thuật:**
  - `BridgeForegroundService.stop()` không dùng `startService` từ nền.
  - `BridgeStateStore` dùng `DateTimeFormatter` (thread-safe) + `_state.update { ... }`.
  - `MqttWsClient.kt`: `@Volatile webSocket`, sửa `shutdown()` để gửi `DISCONNECT` kịp trước khi dừng scheduler, thêm malformed VarInt guard (cả Kotlin & JS).
  - Sửa toàn bộ link `dd552xx3-hub` → `dvt05` trong `README.md` và `MainActivity.kt`.
  - `allowBackup="false"`, `escapeHtml()` escape đủ `"`/`'`, `sw.js` check `res.ok` + nâng cache `tv360-remote-v2`, `server.mjs` check `PUBLIC_DIR + path.sep`.
- **CI (`.github/workflows/build-apk.yml`):**
  - Chạy `gradle testDebugUnitTest` trước khi đóng gói APK.
  - Hỗ trợ ký **Release APK** bằng 4 GitHub Secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`); tự động fallback `assembleDebug` kèm cảnh báo nếu người dùng chưa thêm Secrets, kèm hướng dẫn tạo keystore trong `README.md`.

---

## 6. Giao diện Web Remote & App TV cập nhật

- **Web Remote (`public/`):**
  - **Thanh Telemetry:** Thêm dòng 2 hiển thị ngữ cảnh màn hình TV (`📺 Đang hiện: ...`) + badge động cơ (`Remote v2` / `ADB` / `Trợ năng`).
  - **Thẻ ghép Remote v2 từ xa:** Tự hiện khi Box Online nhưng `pairingState !== 'paired'` — bấm *"Bắt đầu ghép đôi"* → hiện ô nhập **6 ký tự mã trên TV** → bấm *"Xác nhận"*.
  - **Tab 1 — YouTube 1 chạm:** Ô dán link YouTube hoặc gõ từ khóa tiếng Việt + toggle *"Phát luôn video đầu tiên"* (mặc định bật) + nút **Phát ngay** + lưới nút **YouTube yêu thích 1 chạm** (tùy biến thêm/sửa/xóa trong Cài đặt).
  - **Tab 2 — Phím số 0–9:** Kèm toggle *"Tự mở TV360 trước khi bấm số"* (mặc định bật) và tùy chọn *"Bấm OK sau khi nhập số"* trong Cài đặt (mặc định tắt).
  - **Tab 3 — Media & Gõ chữ** · **Tab 4 — Nhật ký MQTT**.
  - **Cài đặt:** Thêm trình sửa nút YouTube yêu thích, bắt buộc PIN ≥ 4 ký tự, tùy chọn ẩn/hiện mật khẩu Broker riêng khi tạo link chia sẻ.
  - **Simulator (`simulator.html`):** Cập nhật đồng bộ Protocol v2 (HMAC-SHA256) + giả lập lệnh `YOUTUBE` & `PAIR_TV_*` để kiểm thử đầy đủ ngay trên trình duyệt không cần Box thật.
- **App TV (`MainActivity.kt` / `activity_main.xml`):**
  - **Mã QR ghép nối hiển thị ngay trên màn hình TV** (sinh offline bằng `com.google.zxing:core`, mã hóa link `https://dvt05.github.io/tv360-remote/#cfg=...` không kèm mật khẩu broker riêng) — điện thoại quét 1 phát là mở thẳng Web Remote đã điền sẵn Mã phòng + PIN.
  - Hiện rõ 4 chỉ báo: **MQTT Cloud**, **Remote v2 (6466)**, **Trợ năng**, **Tối ưu pin**.
  - Nút **Ghép Remote v2** (kèm ô nhập mã 6 ký tự ngay trên TV nếu muốn nhập tại chỗ) & nút **Tắt tiết kiệm pin**.

---

## 7. Kiểm thử & Xác minh

- **Node tests (`tests/mqtt-check.mjs` + `tests/protocol-v2.test.mjs`):** RFC 4231 HMAC-SHA256 vectors, ký & xác thực toàn bộ 9 loại lệnh, tampering detection, replay & PIN length checks, YouTube input validation, share link password redaction.
- **Gradle JVM Unit Tests (`android-bridge/app/src/test/`):**
  - `ProtocolTest`: đối chiếu 100% vector HMAC-SHA256 khớp JS + chống replay.
  - `ProtoWireTest`: encode/decode byte-level `OuterMessage` & `RemoteMessage`.
  - `TvCertStoreTest`: sinh RSA-2048 + X.509v3 DER hợp lệ (`cert.verify(publicKey)`) + pairing SHA-256 secret vector.
  - `YouTubeResolverTest`: chuẩn hóa URL, trích `videoId`/`title` từ HTML mẫu của `/live` và `/results`, chặn scheme/host lạ.
  - `QrCodeGeneratorTest`: xác minh URL ghép nối QR luôn chuẩn hóa đúng Base64URL của Web (`decodeShareConfig`) và luôn loại bỏ mật khẩu Broker riêng.

---

## 8. Những phần để lại cho bước lập kế hoạch / triển khai

- Chi tiết CSS/layout của tab YouTube 1 chạm (giữ nguyên ngôn ngữ thiết kế dark tactile của `styles.css`).
- Danh sách 4–5 nút YouTube mặc định ban đầu (người dùng tự chỉnh/xóa được).
- Hằng số delay chuyển kênh (`1200ms` mở app, `250ms` giữa các phím số) dễ tinh chỉnh.
