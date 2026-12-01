// SubLab: penangkap crash native (SIGSEGV, SIGILL, SIGABRT, SIGBUS, SIGFPE).
// Menulis laporan singkat ke file lalu menyerahkan sinyal ke handler bawaan Android
// (tombstone tetap dibuat seperti biasa).
#pragma once
#include <cstddef>

namespace sublab {

// Pasang handler sinyal. `path` = file tujuan laporan crash native (ditimpa tiap crash).
void crashInstall(const char* path);

// Catat "fase terakhir" (jejak). Aman dipanggil dari thread mana pun.
void crashCrumb(const char* text);

// Tambahkan teks log (mis. log whisper.cpp/ggml) ke ring buffer yang ikut dicetak saat crash.
void crashRingAppend(const char* text, size_t n);

// Siapkan alternate signal stack untuk thread pemanggil bila belum ada.
void crashEnsureAltStack();

}  // namespace sublab
