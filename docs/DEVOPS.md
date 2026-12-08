# DevOps cho WebBooking

Tài liệu này mô tả phần vận hành của dự án: chạy cả hệ thống bằng Docker, giám sát, CI/CD, bảo mật chuỗi cung ứng, sao lưu, theo dõi uptime, và đưa trang lên tên miền riêng qua Cloudflare Tunnel.

| Thành phần | Công cụ | File | Làm gì |
|---|---|---|---|
| Môi trường chạy | Docker Compose | [`docker-compose.yml`](../docker-compose.yml) | PostgreSQL + backend + frontend (nginx); thêm giám sát và tunnel bằng profile |
| Giám sát | Spring Boot Actuator, Prometheus, blackbox-exporter, postgres-exporter, Grafana | [`monitoring/`](../monitoring) | Đo trang có sống không, nhanh hay chậm, số liệu bên trong backend (request, JVM, pool kết nối), tình trạng database; 8 cảnh báo có unit test |
| CI | GitHub Actions | [`ci.yml`](../.github/workflows/ci.yml) | Test backend (cả test đặt trùng phòng trên PostgreSQL thật), lint/test/build frontend, test cấu hình giám sát, smoke test cả hệ thống, build image |
| CD | Render, Vercel, GHCR | [`render.yaml`](../render.yaml) | Render chỉ deploy commit đã qua hết các check; image backend được đẩy lên GitHub Container Registry |
| Bảo mật | CodeQL, gitleaks, Trivy, Dependabot | [`security.yml`](../.github/workflows/security.yml), [`dependabot.yml`](../.github/dependabot.yml) | Tìm lỗ hổng trong code, secret lọt vào commit, CVE trong image, thư viện cũ |
| Sao lưu | pg_dump + gpg | [`backup.yml`](../.github/workflows/backup.yml) | Mỗi đêm dump database production, thử restore, mã hóa rồi giữ 14 ngày |
| Uptime | curl + GitHub Issues | [`uptime.yml`](../.github/workflows/uptime.yml) | 10 phút kiểm tra một lần, sập thì mở issue, sống lại thì tự đóng |
| Tên miền riêng | Cloudflare Tunnel | profile `tunnel` trong compose | Đưa trang chạy trên máy lên `https://booking.duytu205.id.vn` mà không mở cổng router |

## 1. Chạy cả hệ thống trên máy

Cần Docker Desktop (hoặc Docker Engine kèm Compose v2). Mọi biến đều tùy chọn; muốn đổi thì chép [`.env.example`](../.env.example) thành `.env`.

```bash
docker compose up -d --build --wait                          # trang web: http://localhost:8088
docker compose --profile monitoring up -d --build --wait     # thêm Grafana http://localhost:3000, Prometheus http://localhost:9090
bash scripts/smoke-test.sh                                   # trang, API, luật bảo mật; MONITORING=1 để kiểm tra cả giám sát
docker compose --profile monitoring down                     # dừng; thêm -v để xóa luôn dữ liệu
```

- Backend dùng database PostgreSQL riêng trong Docker, không đụng tới Supabase. `SUPABASE_KEY` cố ý không được truyền vào, nên ảnh upload nằm trong container.
- Service `seed` nạp [`data.sql`](../src/main/resources/data.sql) sau khi Flyway tạo bảng. File này còn chèn cột `users.name` mà schema không còn, nên khách sạn, phòng, ảnh được nạp còn user, booking, review thì không. Muốn đăng nhập thử thì đăng ký tài khoản mới.
- Grafana đăng nhập bằng `admin` với mật khẩu mặc định `admin`, chỉ mở trên `127.0.0.1`. Đổi bằng `GRAFANA_ADMIN_PASSWORD` trước khi đưa Grafana ra ngoài.
- Các service chạy lâu dài có `restart: unless-stopped`: Docker khởi động lại chúng sau khi máy khởi động lại hoặc container bị lỗi, trừ khi bạn đã tự dừng.

## 2. Giám sát

Giám sát từ cả bên ngoài lẫn bên trong:

- **blackbox-exporter** (hộp đen) gọi 4 địa chỉ như người dùng thật mỗi 15 giây: backend trực tiếp (`/`, `/hotels`) và qua nginx (`/`, `/proxy/hotels`).
- **Spring Boot Actuator + Micrometer** (hộp trắng) cho Prometheus số liệu từ bên trong backend: số request và thời gian trả lời theo từng API và mã trạng thái (có histogram để tính p95), bộ nhớ JVM, pool kết nối HikariCP.
- **postgres-exporter** đọc thống kê của PostgreSQL: kết nối, giao dịch, deadlock, kích thước, cache hit.
- **Grafana** có sẵn dashboard *WebBooking overview* (trang chủ của Grafana).

Backend mở hai cổng:

| Cổng | Có gì | Ai gọi |
|---|---|---|
| `8080` (`PORT` trên Render) | API, `/livez`, `/readyz` | Trình duyệt; health check của Docker và Render |
| `8081` (`MANAGEMENT_PORT`) | `/actuator/prometheus`, `/actuator/health` | Chỉ Prometheus, qua mạng nội bộ của Docker. Cổng này không được publish ra máy, và Render chỉ đưa cổng `PORT` ra Internet |

- `/livez` (liveness) chỉ cho biết ứng dụng còn chạy. Render dùng nó làm `healthCheckPath`, nên khi database tạm lỗi Render không khởi động lại backend liên tục.
- `/readyz` (readiness) kiểm tra thêm database. Docker dùng nó làm healthcheck của container `backend`.
- Các endpoint nhạy cảm của Actuator (`env`, `heapdump`, `beans`...) không được bật; [`ActuatorEndpointsTest`](../src/test/java/com/Nhom2/booking/config/ActuatorEndpointsTest.java) kiểm tra điều đó, cùng với việc metrics không lộ ra cổng public.

Cảnh báo ([`alerts.yml`](../monitoring/prometheus/alerts.yml)) và unit test của chúng ([`alerts.test.yml`](../monitoring/prometheus/alerts.test.yml)):

| Cảnh báo | Khi nào | Mức |
|---|---|---|
| `EndpointDown` | Một địa chỉ không trả lời 2 phút liền | critical |
| `EndpointSlow` | Trung bình 5 phút chậm hơn 2 giây | warning |
| `ScrapeTargetDown` | Prometheus không lấy được số liệu của một exporter 2 phút | warning |
| `HighServerErrorRate` | Hơn 5% request API trả lỗi 5xx suốt 5 phút (không tính `/livez`, `/readyz`, vì chúng luôn thành công và sẽ che lỗi khi ít người dùng) | critical |
| `DatabasePoolExhausted` | Có thread phải chờ kết nối database suốt 2 phút: cả 5 kết nối trong pool đều đang bận | warning |
| `PostgresDown` | Exporter không kết nối được database 1 phút | critical |
| `PostgresDeadlocks` | Có deadlock trong 10 phút gần nhất | warning |
| `PostgresConnectionsNearLimit` | Dùng quá 80% số kết nối cho phép 5 phút | warning |

```bash
# Kiểm tra cấu hình và chạy unit test của cảnh báo (CI cũng chạy lệnh này)
docker run --rm -v "$PWD/monitoring/prometheus:/etc/prometheus:ro" --entrypoint promtool \
  prom/prometheus:v3.16.0 test rules /etc/prometheus/alerts.test.yml
```

**Sửa dashboard:** sửa file JSON trong [`monitoring/grafana/dashboards`](../monitoring/grafana/dashboards) (sửa trên giao diện sẽ không được lưu), rồi bảo Grafana đọc lại. Grafana 13.3 không tự nhận file đã đổi, kể cả khi đặt `updateIntervalSeconds` (đã thử trên Docker Desktop):

```bash
curl -X POST -u admin:<mật khẩu> http://localhost:3000/api/admin/provisioning/dashboards/reload
# hoặc: docker compose restart grafana
```

Biểu tượng chữ **i** màu xanh trên vài panel database chỉ là thông báo của Prometheus 3: tên các bộ đếm của postgres-exporter không kết thúc bằng `_total`. Số liệu vẫn đúng.

**Thử một deadlock** (để xem panel *Deadlocks in range* và cảnh báo `PostgresDeadlocks` hoạt động): mở 2 cửa sổ `docker compose exec db psql -U booking -d booking`, rồi chạy lần lượt:

```sql
-- Cửa sổ A                                   -- Cửa sổ B
BEGIN; SELECT id FROM rooms WHERE id = 1 FOR UPDATE;
                                              BEGIN; SELECT id FROM rooms WHERE id = 2 FOR UPDATE;
SELECT id FROM rooms WHERE id = 2 FOR UPDATE; -- chờ
                                              SELECT id FROM rooms WHERE id = 1 FOR UPDATE; -- ERROR: deadlock detected
```

Ứng dụng cũng có thể gặp đúng tình huống này: `createBooking` khóa các phòng theo thứ tự trong request, nên hai đơn nhiều phòng đặt theo thứ tự ngược nhau có thể deadlock. Cách sửa là sắp xếp id phòng trước khi khóa (chưa làm).

## 3. CI/CD

Mỗi pull request và mỗi push lên `main` chạy:

| Check | Kiểm tra gì |
|---|---|
| Backend tests | `./mvnw verify` trên PostgreSQL 17: unit test, test phân quyền, khởi động app + Flyway, 8 luồng cùng đặt phòng cuối cùng, endpoint giám sát mở đúng chỗ |
| Frontend lint, test and build | ESLint, Vitest, build Vite |
| Monitoring config and alert rule tests | `promtool check config`, `promtool test rules`, JSON dashboard hợp lệ |
| Full stack (docker compose) smoke test | Dựng cả hệ thống (kể cả giám sát) rồi chạy [`smoke-test.sh`](../scripts/smoke-test.sh) |
| Docker image | Build image backend; trên `main` đẩy lên `ghcr.io/<owner>/webbooking-backend` kèm SBOM và provenance |
| CodeQL, gitleaks, Trivy | Xem mục 4 |

- **Render** ([`render.yaml`](../render.yaml)): `autoDeployTrigger: checksPass` nên commit trên `main` chỉ được deploy khi mọi check của nó đã xanh. Nếu service đã tạo bằng tay, đổi trong *Settings → Build & Deploy → Auto-Deploy* thành *After CI Checks Pass*.
- **Bảo vệ nhánh `main`** (cần quyền admin repo): *Settings → Branches* (hoặc *Rules*) → bắt buộc pull request và chọn các check ở bảng trên. Tên check chỉ hiện ra sau khi workflow đã chạy ít nhất một lần.

## 4. Bảo mật chuỗi cung ứng

- **CodeQL** quét Java và TypeScript bằng bộ `security-extended`, kết quả ở tab *Security → Code scanning*. Nếu repo đang bật *Code security → CodeQL default setup* thì phải tắt nó, vì GitHub không cho chạy cùng lúc với workflow này.
- **gitleaks** chỉ quét các commit mới của push hoặc pull request. Lịch sử cũ có những secret đã đổi (xem `DEVOPS_TODO` mục 1.1), quét lại cũng không giúp gì. Gặp báo nhầm thì thêm comment `# gitleaks:allow` vào đúng dòng đó. Nếu git không đọc được khoảng commit, bước này **báo lỗi** thay vì im lặng cho qua: riêng gitleaks gặp trường hợp đó vẫn báo "no leaks" và thoát với mã 0.
- **Trivy** quét image backend và frontend, đưa kết quả lên tab Security nhưng chưa chặn merge. Với Spring Boot 3.5.7, image backend có 43 lỗi HIGH/CRITICAL đã có bản sửa (07/12/2026). Sau khi lên Spring Boot 3.5.16 và build lại thì còn 24 (08/12/2026):
  - Tomcat 10.1.55 và Jackson 2.21.4: Spring Boot 3.5.16 chưa kèm bản vá. Có thể ghi đè `tomcat.version` và `jackson-bom.version` trong `pom.xml`.
  - OpenSSL và BusyBox của image gốc `eclipse-temurin:17-jre-alpine`: chờ image gốc được build lại, hoặc thêm `apk upgrade --no-cache` vào Dockerfile.
  - `spring-webmvc` 6.2.19: bản vá chỉ có ở Spring Framework 7, nghĩa là phải lên Spring Boot 4.
  - `postgresql` 42.7.3 (ghim trong `pom.xml`, đã có bản 42.7.11) và `guava` (đi kèm `google-api-client`).

  Xử lý xong những lỗi này mới thêm `--exit-code 1`, để từ đó Trivy chặn lỗi mới.
- Trivy và gitleaks chạy bằng image Docker **ghim theo digest**, không dùng `aquasecurity/trivy-action`. Tháng 3/2026, kẻ tấn công đã chuyển 76/77 tag của action đó sang mã độc ([GHSA-69fq-xp46-6x23](https://github.com/aquasecurity/trivy/security/advisories/GHSA-69fq-xp46-6x23)). Hơn nữa, ngay cả bản ghim theo SHA vẫn tải script cài đặt từ một nhánh không ghim.
- **Dependabot** mở pull request mỗi thứ Hai: cập nhật nhỏ (minor, patch) của mỗi hệ sinh thái gộp thành một PR, bản lớn (major) tách riêng. Không tự nâng major của PostgreSQL (phải cùng phiên bản với Supabase), JDK (theo `java.version` trong `pom.xml`) và Node (theo `ci.yml`). Không muốn một bản major thì comment `@dependabot ignore this major version` vào PR đó.

## 5. Sao lưu database production

[`backup.yml`](../.github/workflows/backup.yml) chạy 02:00 giờ Việt Nam mỗi ngày. Nó dump schema `public` của Supabase, **restore thử vào một PostgreSQL trống** (bản backup không restore được thì coi như không có), mã hóa AES-256 rồi giữ 14 ngày dưới dạng artifact.

Bật lên trong *Settings → Secrets and variables → Actions*:

| Loại | Tên | Giá trị |
|---|---|---|
| Secret | `SUPABASE_DB_URL` | Chuỗi **Session pooler** (Supabase → *Connect*), dạng `postgresql://postgres.<project-ref>:<mật khẩu>@aws-0-<region>.pooler.supabase.com:5432/postgres`. Máy chạy của GitHub không có IPv6, mà host trực tiếp `db.<ref>.supabase.co` chỉ có IPv6. |
| Secret | `BACKUP_PASSPHRASE` | Chuỗi ngẫu nhiên dài (ít nhất 20 ký tự). **Lưu thêm một bản ngoài GitHub**, mất là không giải mã được backup. |
| Variable | `BACKUP_ENABLED` | `true` |

Phải mã hóa vì repo đang public: ai đăng nhập GitHub cũng tải được artifact. Khi workflow theo lịch bị lỗi, GitHub gửi email cho người sửa lịch (`cron`) gần nhất.

Khôi phục, nên làm vào database trên máy trước, không ghi đè production:

```bash
gh run download <run-id> --name webbooking-<thời gian>.dump.gpg   # hoặc tải ở tab Actions
gpg --decrypt --output webbooking.dump webbooking-<thời gian>.dump.gpg        # hỏi BACKUP_PASSPHRASE
# Bản dump có lệnh CREATE SCHEMA public, sẽ lỗi trên database đã có schema đó, nên bỏ riêng mục này
pg_restore --list webbooking.dump | grep -v " SCHEMA - public " > restore.list
pg_restore --use-list restore.list --no-owner --no-privileges --dbname <database đích> webbooking.dump
```

## 6. Theo dõi uptime

[`uptime.yml`](../.github/workflows/uptime.yml) chạy 10 phút một lần sau khi khai báo một hoặc cả hai *Variable*:

- `UPTIME_BACKEND_URL`: backend trên Render, ví dụ `https://webbooking-c5iu.onrender.com`.
- `UPTIME_FRONTEND_URL`: trang web, ví dụ `https://booking.duytu205.id.vn`. Kiểm tra cả `/proxy/hotels`, tức đi hết đường trình duyệt → trang → backend → database.

Khi có địa chỉ không trả lời, workflow mở issue nhãn `uptime` (GitHub báo cho người đang watch repo); trả lời lại thì tự đóng issue kèm thời gian sập. Bản thân lần chạy vẫn xanh để không chặn deploy của Render.

Lưu ý:
- Gọi backend Render mỗi 10 phút giữ nó luôn thức (gói free ngủ sau 15 phút không có request). Việc này tốn khoảng 744/750 giờ miễn phí mỗi tháng. Nếu cùng workspace Render có service free khác (ví dụ AuraMall) thì đổi lịch thành `*/30 * * * *`.
- GitHub có thể chạy trễ lịch vài phút, và tự tắt workflow theo lịch nếu repo không có hoạt động trong 60 ngày.
- Gọi `/hotels` thường xuyên cũng giúp database có hoạt động, nhưng đừng dựa vào nó để giữ Supabase khỏi tạm dừng.

## 7. Tên miền riêng `duytu205.id.vn` và Cloudflare Tunnel

### Hiện trạng (kiểm tra ngày 07/12/2026)

- Tên miền đã dùng DNS của Cloudflare (nameserver `beau` và `gina.ns.cloudflare.com`). `id.vn` có trong Public Suffix List, nên gói Cloudflare miễn phí coi `duytu205.id.vn` là một tên miền riêng.
- `duytu205.id.vn` và `www.duytu205.id.vn` đang trỏ tới **một service khác trên Render**. Đừng sửa hai bản ghi này.
- Một tên miền dùng được cho nhiều trang bằng tên miền con, ví dụ:

| Địa chỉ | Trang |
|---|---|
| `booking.duytu205.id.vn` | WebBooking |
| `shop.duytu205.id.vn` | AuraMall |
| `grafana.duytu205.id.vn` | Grafana, chỉ mở sau khi bật Cloudflare Access |

Mỗi tên miền con chỉ chọn **một** trong hai cách dưới đây.

### Cách A: tên miền cho bản đang chạy trên Vercel + Render (không cần máy bạn bật)

1. Vercel → project frontend → *Settings → Domains* → thêm `booking.duytu205.id.vn`. Vercel cho một bản ghi CNAME.
2. Cloudflare → `duytu205.id.vn` → *DNS* → thêm bản ghi CNAME `booking` theo giá trị Vercel đưa, *Proxy status* để **DNS only** (mây xám) cho Vercel tự cấp chứng chỉ HTTPS.
3. Render → backend → *Environment* → `CORS_EXTRA_ORIGINS=https://booking.duytu205.id.vn`, rồi deploy lại.
4. Google Cloud Console → *APIs & Services → Credentials* → OAuth client của `VITE_GOOGLE_CLIENT_ID` → thêm `https://booking.duytu205.id.vn` vào *Authorized JavaScript origins*, nếu không nút đăng nhập Google sẽ lỗi `origin_mismatch`.

### Cách B: chạy trên máy của bạn, đưa ra Internet bằng Cloudflare Tunnel

`cloudflared` mở kết nối **từ máy bạn ra** Cloudflare. Vì vậy không cần IP tĩnh, không phải mở cổng router, và không lộ IP nhà. Cloudflare lo HTTPS.

1. Cloudflare → *Zero Trust → Networks → Tunnels* → *Create a tunnel* → loại **Cloudflared** → đặt tên (ví dụ `webbooking`) → ở bước cài đặt chọn **Docker** rồi chép phần token sau `--token` trong lệnh mẫu. Token là bí mật: chỉ dán vào file `.env`, không gửi qua chat, không commit.
2. Trong tunnel → *Public Hostname* (giao diện mới gọi là *Published application routes*) → thêm: subdomain `booking`, domain `duytu205.id.vn`, service **HTTP**, URL **`frontend:80`** (tên service trong compose, không phải `localhost`). Cloudflare tự tạo bản ghi DNS.
3. Trong `.env` bên cạnh `docker-compose.yml`:
   ```
   CLOUDFLARE_TUNNEL_TOKEN=<token>
   CORS_EXTRA_ORIGINS=https://booking.duytu205.id.vn
   ```
4. Chạy và kiểm tra:
   ```bash
   docker compose --profile tunnel --profile monitoring up -d --build --wait
   CORS_EXTRA_ORIGINS=https://booking.duytu205.id.vn bash scripts/smoke-test.sh
   docker compose logs cloudflared        # thấy "Registered tunnel connection" là đã nối
   ```
5. Thêm `https://booking.duytu205.id.vn` vào Google OAuth như bước 4 của cách A.

Mở thêm trang khác qua cùng tunnel: thêm Public Hostname mới. Ví dụ AuraMall đang chạy ở cổng 80 của máy thì dùng URL `host.docker.internal:80`, và nhớ cấu hình CORS/OAuth của AuraMall cho tên miền mới.

**Grafana:** chỉ mở `grafana.duytu205.id.vn` (URL `grafana:3000`) sau khi:
- tạo *Zero Trust → Access → Applications → Self-hosted* cho tên miền đó, với policy chỉ cho phép email của bạn (đăng nhập bằng mã gửi qua email; miễn phí tới 50 người);
- đổi `GRAFANA_ADMIN_PASSWORD`.

**Không bao giờ** đưa Prometheus ra Internet: nó không có đăng nhập.

### Về chuyện chạy 24/24

Tunnel chỉ là đường nối, nó không giữ cho trang chạy. Theo cách B, trang chỉ sống khi máy đang bật, Docker đang chạy và có mạng. Muốn gần 24/24 trên máy Windows:

- Docker Desktop → *Settings → General* → bật *Start Docker Desktop when you sign in*. Compose đã đặt `restart: unless-stopped` để các container tự chạy lại theo Docker.
- Windows → *Power & battery* → *Sleep* để **Never** khi cắm điện.
- Docker Desktop chỉ chạy sau khi đăng nhập Windows, nên sau khi Windows Update khởi động lại máy, trang tắt tới khi bạn đăng nhập. Đặt *Active hours* để máy không tự khởi động lại vào giờ cần trang chạy.
- Khai báo `UPTIME_FRONTEND_URL=https://booking.duytu205.id.vn` (mục 6) để được báo khi trang sập.

Muốn chạy 24/24 thật mà không bật máy cá nhân:
- dùng **cách A** (Vercel + Render + Supabase, có uptime giữ Render thức); hoặc
- đặt đúng compose này lên một máy luôn bật (VPS, máy ảo Always Free của Oracle Cloud, laptop cũ hoặc mini PC chạy Linux). Chỉ cần chép `.env` sang, cùng một token, cùng một lệnh.

### Gỡ lỗi

| Hiện tượng | Nguyên nhân thường gặp |
|---|---|
| Log `cloudflared` báo `requires the ID or name of the tunnel` | Chưa có `CLOUDFLARE_TUNNEL_TOKEN` trong `.env` |
| Cloudflare báo lỗi 1033 | Tunnel chưa kết nối: `cloudflared` không chạy hoặc token sai |
| Cloudflare báo 502 Bad Gateway | Stack chưa chạy, hoặc URL trong Public Hostname không phải `frontend:80` |
| Trang mở được nhưng đăng nhập báo lỗi 403, chat không kết nối | `CORS_EXTRA_ORIGINS` thiếu hoặc sai (có `https://`, không có `/` ở cuối); sửa `.env` rồi `docker compose up -d backend` |
| Đăng nhập Google báo `origin_mismatch` | Chưa thêm tên miền vào *Authorized JavaScript origins* |

## 8. Việc còn lại

- **Gửi cảnh báo ra ngoài** (email, Telegram) bằng Alertmanager; gom log bằng Loki; tracing bằng OpenTelemetry.
- Xử lý 24 lỗi Trivy còn lại (mục 4), rồi cho Trivy chặn merge.
- Sửa [`data.sql`](../src/main/resources/data.sql) cho khớp schema (cột `users.name`, mật khẩu chưa mã hóa).
- Sắp xếp id phòng trước khi khóa trong `createBooking` (deadlock ở mục 2).
