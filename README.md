# Kripto Alarm (native arka plan servisi)

- Arayüz: `app/src/main/assets/www/index.html` (eski sayfanın yamalı hali, simülatör dahil)
- Arka plan: `WatchService` (foreground service) + `Engine` — Midas listesindeki coinleri
  Binance (WebSocket), Gate, MEXC, Bybit, OKX, KuCoin, Bitget ve DexScreener'dan izler.
- Eşik/süre ve Midas listesi sayfadan ayarlanır, servis 5 sn içinde alır.
- Her alarm ayrı bildirim; geçmiş sayfada "Alarmlar" listesinde görünür.

## APK üretme
GitHub'a yükle -> Actions -> "Build APK" -> Artifacts -> KriptoAlarm-APK.
Workflow dosyası `.github/workflows/build.yml` yolunda olmalı.

## Telefon ayarı (önemli)
İlk açılışta bildirim iznini ve "pil optimizasyonunu yoksay" iznini ver.
Xiaomi/Oppo/Huawei: Otomatik başlatma + pil kısıtlaması yok.
Samsung: Pil > Arka plan kullanım sınırları > Uykuya alınmayan uygulamalar'a ekle.
