# Monitorinq (Prometheus + Grafana)

Bu sənəd serverin resurslarını, tətbiqin vəziyyətini və əsas biznes sayğaclarını izləmə sistemini təsvir edir. Bütün alətlər pulsuz və açıq mənbəlidir. Hamısı öz serverimizdə işləyir.

## Tərkib

| Servis | Vəzifəsi | RAM limiti |
|---|---|---|
| **Prometheus** | Metrikləri (ölçülən göstəriciləri) 15 saniyədən bir toplayıb saxlayır. Saxlama müddəti 15 gündür, ən çox 2 GB | 512 MB |
| **node-exporter** | Serverin CPU, RAM, disk və şəbəkə göstəriciləri | 64 MB |
| **cAdvisor** | Hər konteynerin CPU və RAM istifadəsi | 160 MB |
| **Grafana** | Qrafiklər və xəbərdarlıqlar, `https://<APP_MONITOR_DOMAIN>` ünvanında | 256 MB |

Real istifadə adətən 250–400 MB olur.

Bu servislər `docker-compose.monitoring.yml` faylındadır. Bu, ayrıca compose layihəsidir (`tapstamp-monitoring`) və `scripts/deploy.sh` ona toxunmur. Monitorinq dayansa da tətbiq işləməyə davam edir.

Monitorinq əsas layihənin `tapstamp_edge` şəbəkəsinə qoşulur:
- Prometheus backend-in `/actuator/prometheus` endpoint-ini oxuyur. Deploy zamanı iki backend nüsxəsi işləyirsə, hər ikisini ayrıca oxuyur.
- nginx `APP_MONITOR_DOMAIN` ünvanına gələn sorğuları Grafana-ya ötürür.

## Təhlükəsizlik

- `/actuator/prometheus` internetə açıq deyil, çünki nginx `/actuator`-un health-dan başqa bütün yollarına 404 qaytarır.
- Bundan əlavə, backend sorğuda `Authorization: Bearer <APP_METRICS_TOKEN>` başlığını tələb edir. Token boşdursa, endpoint heç kimə açılmır. Kod: `MetricsTokenAuthorization`.
- Grafana-ya yalnız parolla girmək olar. Qeydiyyat və anonim giriş söndürülüb.
- Prometheus, node-exporter və cAdvisor-un portları xaricə çıxarılmayıb. Onlar yalnız daxili `monitoring` şəbəkəsindədir.

## Panellər (TrendStamp qovluğu)

- **Server:** CPU, RAM, disk, load (yük), şəbəkə, disk oxuma və yazma, konteynerlər üzrə CPU və RAM.
- **Tətbiq:**
  - işləyən backend nüsxələrinin sayı, sorğu/saniyə, p50/p95/p99 cavab vaxtı (sorğuların 50/95/99%-i bu müddətdən tez cavab alır), 5xx faizi;
  - ən yavaş və ən çox xəta verən endpoint-lər;
  - JVM heap (Java yaddaşı) və GC (yaddaş təmizləmə);
  - Hikari (bazaya bağlantı hovuzu), thread-lər.
- **Biznes:** şirkət üzrə NFC möhür cəhdləri və rədd səbəbləri (xəta kodu), hədiyyə istifadəsi, SMS göndərişləri. Yuxarıdakı "Şirkət" filtri ilə bir və ya bir neçə şirkəti seçmək olar.

Biznes panelindəki rəqəmlər əməliyyat izləməsi üçündür. Göstəricilər panelinin hesabatları (`docs/metrics.md`) isə bazadan hesablanır və dəqiq mənbə odur. Sayğaclar backend yenidən başlayanda sıfırlanır, `increase()` bunu nəzərə alır. Möhür sayğacına (`result="OK"`) təsdiq gözləyən möhürlər də daxildir.

Panellər əl ilə redaktə olunmur. Dəyişiklik `infra/monitoring/grafana/gen-dashboards.cjs` faylında edilir, sonra bu əmr işə salınır:

```powershell
node infra/monitoring/grafana/gen-dashboards.cjs
```

Grafana faylları təxminən 10 saniyəyə yenidən oxuyur.

## Tətbiqin metrikləri

| Metrik | Etiketlər | Mənbə |
|---|---|---|
| `http_server_requests_seconds_*` | `method`, `uri`, `status`, `outcome` | Spring (avtomatik) |
| `jvm_*`, `process_*`, `hikaricp_*` | | Spring/Micrometer (avtomatik) |
| `tapstamp_stamp_claims_total` | `tenant` (slug), `result` (`OK` və ya xəta kodu) | `StampClaimService.claim` |
| `tapstamp_giftcard_redemptions_total` | `tenant` | `GiftCardRedemptionService.redeem` |
| `tapstamp_sms_messages_total` | `purpose` (`OTP`/`CAMPAIGN`), `status` (`SENT`/`FAILED`) | `SmsLog.record` |

Biznes sayğacları `az.tapstamp.shared.metrics.BusinessMetrics` ilə yazılır. Etiketə yalnız sayı məhdud olan dəyərlər qoyulur: şirkət slug-ı, xəta kodu və s. Telefon, müştəri ID-si kimi dəyərlər heç vaxt etiket olmur.

## Xəbərdarlıqlar

Xəbərdarlıqlar `infra/monitoring/grafana/provisioning/alerting/tapstamp.yml` faylındadır. Alıcı `MONITOR_ALERT_EMAIL` ünvanıdır.

| Xəbərdarlıq | Şərt |
|---|---|
| Backend cavab vermir | 2 dəqiqə ərzində heç bir backend nüsxəsi oxunmur |
| Disk dolur | `/` 85%-dən çox, 10 dəqiqə |
| RAM | 90%-dən çox, 10 dəqiqə |
| 5xx xətaları | 5%-dən çox, 5 dəqiqə (trafik dəqiqədə 6 sorğudan çox olanda) |
| JVM heap | 90%-dən çox, 10 dəqiqə |

TLS sertifikatlarını certbot avtomatik yeniləyir. Yeniləmə alınmasa, vəziyyət platforma panelində görünür. Bunun üçün ayrıca xəbərdarlıq qurulmayıb.

## Serverdə quraşdırma

1. **DNS.** `monitor.trendsolutions.az` (və ya seçdiyiniz ad) üçün serverin IP-sinə yönələn A qeydi yaradın.
2. **`.env`-ə əlavə edin.** Tokenləri `openssl rand -hex 24` ilə yaradın:
   ```
   APP_MONITOR_DOMAIN=monitor.trendsolutions.az
   APP_METRICS_TOKEN=<təsadüfi>
   GRAFANA_ADMIN_PASSWORD=<təsadüfi>
   MONITOR_ALERT_EMAIL=<email>
   GRAFANA_SMTP_ENABLED=true
   ```
3. **Tətbiqi yeniləyin.** Adi deploy ilə backend yeni dəyişənləri alır. nginx yeni domen blokunu oxuyur və certbot sertifikatı alır:
   `./scripts/deploy.sh`, sonra `./scripts/deploy.sh --only nginx`.
4. **Monitorinqi işə salın:**
   ```
   docker compose -f docker-compose.monitoring.yml up -d
   ```
5. `https://monitor.trendsolutions.az` ünvanını açın və `admin` / `GRAFANA_ADMIN_PASSWORD` ilə daxil olun.

**Yeniləmə:** `git pull`, sonra `docker compose -f docker-compose.monitoring.yml up -d`. Panel və xəbərdarlıq faylları mount olunub. Onlar dəyişəndə `docker compose -f docker-compose.monitoring.yml restart grafana` kifayətdir.

## Lokal (dev)

```
bash scripts/gen-dev-certs.sh monitor.localhost
docker compose -f docker-compose.monitoring.yml up -d
```

Sonra `https://monitor.localhost` ünvanını açın. `.env`-də `APP_METRICS_TOKEN` və `GRAFANA_ADMIN_PASSWORD` dolu olmalıdır. Docker Desktop-da node-exporter Windows-u yox, Docker-in Linux virtual maşınını ölçür.
