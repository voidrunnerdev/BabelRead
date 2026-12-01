# BabelRead

[![APK derlemesi](https://github.com/voidrunnerdev/BabelRead/actions/workflows/build-apk.yml/badge.svg)](https://github.com/voidrunnerdev/BabelRead/actions/workflows/build-apk.yml)
[![Son sürüm](https://img.shields.io/github/v/release/voidrunnerdev/BabelRead?label=son%20s%C3%BCr%C3%BCm)](https://github.com/voidrunnerdev/BabelRead/releases/latest)
[![Lisans: MIT](https://img.shields.io/badge/lisans-MIT-blue.svg)](LICENSE)
[![Android 7.0+](https://img.shields.io/badge/Android-7.0%2B-3DDC84.svg)](https://developer.android.com)

BabelRead, manga, manhwa ve webtoon okumak için geliştirilmiş açık kaynak bir Android uygulamasıdır. Mihon/Keiyoushi eklentilerini destekler; kütüphane, çevrimdışı indirme, cihaz üstü konuşma balonu tespiti, yapay zekâ tabanlı arka plan onarımı (inpainting), çizgi roman dizgisi (typesetting) ve isteğe bağlı çeviri özelliklerini tek yerde toplar.

## İndirme

En güncel APK için [Releases](https://github.com/voidrunnerdev/BabelRead/releases/latest) sayfasını kullan. APK'yı indirdikten sonra cihazda "bilinmeyen kaynaklardan yükleme" iznini vererek kurabilirsin.

Sürümler aynı sürüm imzalama anahtarıyla imzalanır; bu sayede yeni APK'yı eskisinin üzerine güncelleme olarak kurabilirsin.

## Özellikler

### Eklentiler ve kaynaklar
- **Mihon/Keiyoushi uyumluluğu:** Keiyoushi imzasıyla doğrulanan eklenti APK'larını yükler.
- **Eklenti mağazası:** GitHub tabanlı depoları ekleyerek indeksi tarar, güncellemeleri kontrol eder.
- **Dil bazlı varyantlar:** Çok dilli eklentilerde (ör. MangaDex) yalnızca istediğin dil kaynaklarını kurar.
- **Yerel içerik:** CBZ, ZIP, CBR, RAR ve PDF dosyalarını ya da cihazdaki klasörleri SAF (Storage Access Framework) üzerinden kütüphaneye ekler.
- **Toplu CBZ içe aktarma ve manga birleştirme:** Klasör taramasıyla serileri toplu içe aktarır, çoklu seçimle tek manga altında birleştirir.

### Cihaz Üstü Yapay Zekâ, OCR ve Çeviri
- **Çift model balon & serbest metin tespiti:** Cihaz üstü `YOLO11s-seg` (segmentasyon konturlu) ve `RT-DETR-v2` ONNX modelleri konuşma balonlarını, balonsuz serbest metinleri (`text_free`) ve ses efektlerini (SFX) ayırır.
- **Hibrit OCR (PP-OCRv5 + ML Kit):** Çok dilli ve özel İngilizce `PP-OCRv5` ONNX modelleri (CTC Prefix Beam Search, 30.000 kelimelik sözlük düzeltme, bitişik satır ayırıcı) ve Google ML Kit desteği (Latin, Japonca, Korece, Çince).
- **AOT-GAN Arka Plan Onarımı (Inpainting):** Balonsuz serbest metinleri, yarı saydam/pastel webtoon balonlarını, siyah-beyaz haleli yazıları ve renkli (pembe/kırmızı/mavi) metinleri çizimi bozmadan temizler.
- **Çizgi Roman Dizgisi (Typesetting V2):** Tam Türkçe karakter destekli (`ğ, ş, ı, İ, ö, ü, ç`) `Balsamiq Sans` fontu, elmas/oval dengeli satır kırma, sayfa geneli punto uyumu (`PageFontHarmonizer`), orijinal metin renk/kontur örnekleme (`OriginalTextStyleSampler`) ve sola hizalı etiket koruma.
- **Çeviri motorları:** Otomatik, Google, DeepL, ML Kit ve isteğe bağlı Gemini desteği; uzun basarak kalıcı çeviri düzeltme ve dokunarak orijinali görme.

### Performans ve Okuyucu
- **Mobil ONNX optimizasyonu:** Disk önbellekli füzyonlu grafik yükleme, CPU arena tahsisçisi ve UI akıcılığını koruyan sıfır busy-spinning (`OnnxSessionFactory`).
- **Bellek ve arayüz optimizasyonu:** Toplu JNI piksel okuma, sıfır tahsisli doğal dosya sıralaması, düşük bellek anında otomatik maske önbelleği temizliği ve sayfa bazlı Jetpack Compose recomposition yalıtımı.
- Webtoon için dikey kaydırma, manga için yatay sayfa modu, çevrimdışı okuma ve yeni bölüm bildirimleri.

### İzinler ve Gizlilik
Uygulama yalnızca şu 3 Android iznini ister (`AndroidManifest.xml`):
- `INTERNET` ve `ACCESS_NETWORK_STATE`: Eklenti kaynakları ve isteğe bağlı çeviri API'leri için.
- `POST_NOTIFICATIONS`: Yeni bölüm ve indirme bildirimleri için (Android 13+ isteğe bağlı).

Ek depolama, konum, rehber veya kamera izni istenmez; yerel dosyalar yalnızca kullanıcının seçtiği SAF klasörleri üzerinden okunur. Uygulama hiçbir manga içeriği veya eklenti deposu barındırmaz; girilen API anahtarları cihazda şifreli (`EncryptedSharedPreferences`) olarak saklanır.

## Teknoloji

| Katman | Teknoloji |
| --- | --- |
| Dil | Kotlin |
| Arayüz | Jetpack Compose, Material 3 |
| Mimari | MVVM, StateFlow, Coroutines |
| Veritabanı | Room, DataStore |
| Eklentiler | Mihon/Keiyoushi ABI, DexClassLoader |
| Görüntü & Yapay Zekâ | ONNX Runtime Android (YOLO11s-seg, RT-DETR-v2, PP-OCRv5, AOT-GAN), Google ML Kit |
| Ağ | OkHttp, Jsoup |
| Arka plan | WorkManager |

## Derleme

### Gereksinimler
- JDK 17 veya 21
- Android SDK 36.1 ve Build Tools 36
- Gradle 9.3.1 (veya güncel Android Studio)

### Komut satırı
```bash
gradle :app:assembleDebug
```

Hata ayıklama APK'sı `app/build/outputs/apk/debug/app-debug.apk` konumunda oluşur.

### Sürüm APK'sı
```bash
KEYSTORE_PATH=/yol/my-upload-key.jks \
STORE_PASSWORD=... \
KEY_PASSWORD=... \
gradle :app:assembleRelease
```

İmza anahtarı depoda tutulmaz. CI (`.github/workflows/build-apk.yml`), anahtarı `BABELREAD_KEYSTORE_BASE64`, `BABELREAD_STORE_PASSWORD` ve `BABELREAD_KEY_PASSWORD` secret'larından okur.

## Gömülü Modeller, Fontlar ve Lisanslar

| Bileşen | Konum | Lisans |
| --- | --- | --- |
| BabelRead kaynak kodu | `app/src/` | [MIT Lisansı](LICENSE) |
| RT-DETR-v2 balon detektörü | `assets/models/rtdetr_v2.onnx` | [Apache-2.0](LICENSE-APACHE-2.0.txt) |
| PP-OCRv5 tespit & tanıma (Çok dilli + EN) | `assets/models/ppocrv5_*.onnx`, `en_PP-OCRv5_mobile_rec.onnx` | [Apache-2.0](LICENSE-APACHE-2.0.txt) |
| YOLO11s-seg segmentasyon modeli | `assets/models/yolo11s_seg.onnx` | [AGPL-3.0](LICENSE-AGPL-3.0.txt) |
| AOT-GAN manga inpainting modeli | `assets/models/aot_manga.onnx` | [GPL-3.0](LICENSE-GPL-3.0.txt) |
| Balsamiq Sans, Comic Neue, Bangers fontları | `res/font/*.ttf` | [SIL OFL-1.1](LICENSE-OFL-1.1.txt) |

Tüm üçüncü taraf model, font ve kütüphane bildirimleri için [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) dosyasına bak.

## Yasal Uyarı
BabelRead bağımsız bir açık kaynak projedir; Tachiyomi, Mihon, Keiyoushi veya herhangi bir içerik sağlayıcısıyla bağlantılı değildir. Eklenen depoların ve erişilen içeriklerin kullanım sorumluluğu kullanıcıya aittir. Manga, manhwa ve webtoon içeriklerinin telif hakları ilgili yazar, çizer ve yayıncılara aittir.
