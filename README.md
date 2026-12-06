# Kasir Mini (Spring Boot + Hibernate + PostgreSQL + Spring AI)

Aplikasi web *Point of Sale* (POS) sederhana berbasis Java untuk mengelola kategori dan produk (CRUD), mencatat transaksi penjualan (stok berkurang otomatis dengan *pessimistic locking*, gagal = *rollback*), melihat riwayat omzet, dan mencetak struk. Dilengkapi asisten percakapan berbasis **Spring AI 1.0.0** dengan lapisan pelindung keandalan HTTP (`LlmCallGuardInterceptor`) untuk pencarian produk, pemeriksaan stok, tambah stok, serta pencatatan transaksi dengan konfirmasi dua tahap.

**Teknologi:** Java 17, Spring Boot 3.4.5, Spring AI 1.0.0 (Naraya OpenAI-compatible API), Spring MVC, Spring Data JPA / Hibernate ORM, Thymeleaf, PostgreSQL, dan JUnit 5.

---

## 1. Siapkan PostgreSQL

Pastikan service PostgreSQL berjalan. Panduan ini menggunakan PostgreSQL lokal dengan konfigurasi berikut:

```text
Host     : localhost
Port     : 5432
Database : kasir
Username : admin
Password : admin
```

### Setup database melalui PowerShell (tanpa pgAdmin)

Pastikan perintah `psql` sudah dikenali oleh PowerShell:

```powershell
psql --version
```

> Jika `psql` belum dikenali, tambahkan folder `bin` PostgreSQL ke `PATH` untuk sesi PowerShell saat ini (sesuaikan angka `18` dengan versi PostgreSQL yang terpasang):
> ```powershell
> $env:Path = "C:\Program Files\PostgreSQL\18\bin;$env:Path"
> ```

Buat atau reset user aplikasi `admin`:

```powershell
psql -U postgres -h localhost -p 5432 -d postgres -c "DO `$`$ BEGIN IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'admin') THEN ALTER ROLE admin WITH LOGIN PASSWORD 'admin'; ELSE CREATE ROLE admin WITH LOGIN PASSWORD 'admin'; END IF; END `$`$;"
```

Masukkan password user `postgres` saat diminta. Hapus database lama jika ingin memulai dari kondisi bersih, lalu buat ulang database `kasir`:

```powershell
psql -U postgres -h localhost -p 5432 -d postgres -c "DROP DATABASE IF EXISTS kasir WITH (FORCE);"
psql -U postgres -h localhost -p 5432 -d postgres -c "CREATE DATABASE kasir OWNER admin;"
```

> Perintah `DROP DATABASE` menghapus seluruh data lama. Lewati perintah tersebut jika ingin mempertahankan data.

Berikan akses ke schema `public`:

```powershell
psql -U postgres -h localhost -p 5432 -d kasir -c "GRANT ALL ON SCHEMA public TO admin; ALTER SCHEMA public OWNER TO admin;"
```

Tes login menggunakan user aplikasi:

```powershell
psql -U admin -h localhost -p 5432 -d kasir
```

Masukkan password `admin`. Jika muncul prompt `kasir=#`, koneksi berhasil. Keluar dari `psql` dengan perintah `\q`.

---

## 2. Jalankan Aplikasi

Buka terminal pada direktori root proyek yang berisi `pom.xml`, lalu jalankan:

```powershell
mvn spring-boot:run
```

Buka `http://localhost:8080` di browser. Tabel database dibuat otomatis (`ddl-auto=update`) dan data contoh (2 kategori, 4 produk) diisi otomatis oleh `DataSeeder` saat database masih kosong.

Konfigurasi database dapat diubah tanpa mengedit file menggunakan *environment variable*:

```powershell
$env:DB_URL="jdbc:postgresql://localhost:5432/kasir"
$env:DB_USER="admin"
$env:DB_PASSWORD="admin"
mvn spring-boot:run
```

---

## 3. Chatbot AI (Spring AI + Naraya + HTTP Guard)

Asisten AI memakai **Spring AI 1.0.0** melalui API *OpenAI-compatible* Naraya (`https://router.bynara.id`) dengan model `gpt-6-luna`. Kredensial `NARAYA_API_KEY` disimpan secara lokal pada berkas `.env` (sudah terdaftar di `.gitignore` sehingga tidak ikut terunggah ke Git).

```powershell
# Pastikan berkas .env sudah berisi NARAYA_API_KEY, kemudian jalankan:
mvn spring-boot:run
```

Buka `http://localhost:8080/chat`. Fitur dan perlindungan yang tersedia meliputi:
* **Manajemen Katalog & Transaksi (`@Tool`):** Pencarian produk, tambah produk, tambah stok, ringkasan omzet, riwayat transaksi terbaru, serta pencatatan transaksi dan penghapusan produk dengan konfirmasi dua tahap berbasis `HttpSession`.
* **Lapisan Keandalan HTTP (`LlmCallGuardInterceptor`):** Mengimplementasikan kontrak keandalan enam klausul (`C1–C6`) pada batas `RestClient`, mencakup *retry* selektif untuk galat sementara (`5xx`, *timeout*), kepatuhan terhadap header `Retry-After` pada HTTP `429`, penghentian dini galat permanen (`401`, JSON rusak), serta validasi keberadaan elemen `choices` pada respons HTTP `200`.

---

## 4. Pengujian Reliabilitas LLM & Benchmark (Fault Injection)

Pengujian otomatis menggunakan basis data **H2 in-memory** (dikonfigurasi melalui `@TestPropertySource`) dan peladen tiruan lokal `ScriptedOpenAiServer` (`127.0.0.1`), sehingga dapat dijalankan secara deterministik tanpa memerlukan koneksi PostgreSQL maupun kuota API Naraya.

Jalankan rangkaian benchmark injeksi kesalahan (`S01–S09`) dan pengukuran *overhead* latensi ($N = 100$ panggilan sukses) dengan perintah:

```powershell
.\mvnw.cmd test -Dtest=LlmReliabilityBenchmarkTest
```

*(Atau gunakan `mvn test -Dtest=LlmReliabilityBenchmarkTest` jika Maven terpasang secara global).*

---

## Halaman Web

| URL | Fungsi |
| :--- | :--- |
| `/` | Dashboard: ringkasan omzet, jumlah transaksi, dan stok menipis |
| `/produk` | Daftar, pencarian, tambah, ubah, dan hapus produk |
| `/kategori` | Tambah dan hapus kategori produk |
| `/kasir` | Antarmuka kasir manual dan proses *checkout* |
| `/transaksi` | Riwayat seluruh transaksi penjualan |
| `/transaksi/{id}` | Detail dan cetak struk transaksi |
| `/chat` | Asisten kasir berbasis Spring AI dengan konfirmasi transaksi |

---

## Struktur Proyek

```text
src/
├── main/
│   ├── java/com/kasir/
│   │   ├── KasirSpringApplication.java
│   │   ├── config/
│   │   │   ├── DataSeeder.java
│   │   │   ├── LlmCallGuardInterceptor.java
│   │   │   └── SpringAiReliabilityConfig.java
│   │   ├── controller/
│   │   │   ├── ChatController.java
│   │   │   ├── HomeController.java
│   │   │   ├── KategoriController.java
│   │   │   ├── ProdukController.java
│   │   │   └── TransaksiController.java
│   │   ├── entity/
│   │   │   ├── DetailTransaksi.java
│   │   │   ├── Kategori.java
│   │   │   ├── Produk.java
│   │   │   └── Transaksi.java
│   │   ├── repository/
│   │   │   ├── KategoriRepository.java
│   │   │   ├── ProdukRepository.java
│   │   │   └── TransaksiRepository.java
│   │   └── service/
│   │       ├── ChatAssistantService.java
│   │       ├── KasirService.java
│   │       ├── ProductTools.java
│   │       └── TransactionTools.java
│   └── resources/
│       ├── application.properties
│       ├── static/css/style.css
│       └── templates/
└── test/
    └── java/com/kasir/benchmark/
        ├── LlmReliabilityBenchmarkTest.java
        └── ScriptedOpenAiServer.java
```

---

## Catatan Teknis

* Produk yang sudah pernah terjual tidak dapat dihapus (terikat *foreign key* pada `detail_transaksi`); aplikasi akan menampilkan pesan peringatan.
* `KasirService.checkout` mengunci baris produk menggunakan `PESSIMISTIC_WRITE` agar stok tetap konsisten saat terjadi transaksi bersamaan.
* Transaksi melalui asisten AI selalu menampilkan ringkasan keranjang dan meminta token konfirmasi eksplisit sebelum stok dikurangi di database.