/*
 * JNI implementation for org.codejive.miniterm.windows.WinConsoleNative.
 * Wraps Windows console API (Kernel32) functions.
 *
 * Build on Windows with MSVC:
 *   cl /LD /O2 /I%JAVA_HOME%\include /I%JAVA_HOME%\include\win32
 *      /Fe:miniterm-console.dll WinConsoleNative.c kernel32.lib
 *
 * Cross-compile from Linux with MinGW-w64:
 *   x86_64-w64-mingw32-gcc -shared -O2
 *      -I$JAVA_HOME/include -Isrc/main/native/win32
 *      -o miniterm-console.dll WinConsoleNative.c -lkernel32
 */

#ifdef _WIN32
#include <windows.h>
#else
/* Cross-compilation stubs for syntax checking on non-Windows hosts */
#include <stdint.h>
typedef void* HANDLE;
typedef unsigned long DWORD;
typedef int BOOL;
typedef struct { short X; short Y; } COORD;
#define INVALID_HANDLE_VALUE ((HANDLE)(intptr_t)-1)
#define TRUE 1
#define FALSE 0
#define KEY_EVENT 0x0001
#define WINDOW_BUFFER_SIZE_EVENT 0x0004
typedef struct { int bKeyDown; unsigned short wRepeatCount; unsigned short wVirtualKeyCode; union { unsigned short UnicodeChar; } uChar; unsigned long dwControlKeyState; } KEY_EVENT_RECORD;
typedef struct { COORD dwSize; } WINDOW_BUFFER_SIZE_RECORD;
typedef struct { unsigned short EventType; union { KEY_EVENT_RECORD KeyEvent; WINDOW_BUFFER_SIZE_RECORD WindowBufferSizeEvent; } Event; } INPUT_RECORD;
typedef struct { short Left; short Top; short Right; short Bottom; } SMALL_RECT;
typedef struct { COORD dwSize; COORD dwCursorPosition; unsigned short wAttributes; SMALL_RECT srWindow; COORD dwMaximumWindowSize; } CONSOLE_SCREEN_BUFFER_INFO;
BOOL GetConsoleMode(HANDLE h, DWORD* m) { return FALSE; }
BOOL SetConsoleMode(HANDLE h, DWORD m) { return FALSE; }
unsigned int GetConsoleOutputCP(void) { return 65001; }
BOOL GetConsoleScreenBufferInfo(HANDLE h, CONSOLE_SCREEN_BUFFER_INFO* i) { return FALSE; }
BOOL ReadConsoleInputW(HANDLE h, INPUT_RECORD* r, DWORD n, DWORD* read) { return FALSE; }
BOOL WriteConsoleW(HANDLE h, const void* b, DWORD n, DWORD* w, void* r) { return FALSE; }
#endif

#include <jni.h>

JNIEXPORT jlong JNICALL Java_org_codejive_miniterm_windows_WinConsoleNative_openConsole
  (JNIEnv *env, jclass cls, jboolean input)
{
#ifdef _WIN32
    HANDLE h = CreateFileW(input ? L"CONIN$" : L"CONOUT$",
                          GENERIC_READ | GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE,
                          NULL, OPEN_EXISTING, 0, NULL);
    return (jlong)(intptr_t)h;
#else
    return -1L;
#endif
}

JNIEXPORT void JNICALL Java_org_codejive_miniterm_windows_WinConsoleNative_closeHandle
  (JNIEnv *env, jclass cls, jlong handle)
{
#ifdef _WIN32
    CloseHandle((HANDLE)(intptr_t)handle);
#endif
}

JNIEXPORT void JNICALL Java_org_codejive_miniterm_windows_WinConsoleNative_cancelConsoleRead
  (JNIEnv *env, jclass cls, jlong handle)
{
#ifdef _WIN32
    CancelIoEx((HANDLE)(intptr_t)handle, NULL);
#endif
}

JNIEXPORT jint JNICALL Java_org_codejive_miniterm_windows_WinConsoleNative_getConsoleMode
  (JNIEnv *env, jclass cls, jlong handle)
{
#ifdef _WIN32
    DWORD mode;
    if (!GetConsoleMode((HANDLE)(intptr_t)handle, &mode))
        return -1;
    return (jint)mode;
#else
    return -1;
#endif
}

JNIEXPORT jboolean JNICALL Java_org_codejive_miniterm_windows_WinConsoleNative_setConsoleMode
  (JNIEnv *env, jclass cls, jlong handle, jint mode)
{
#ifdef _WIN32
    return SetConsoleMode((HANDLE)(intptr_t)handle, (DWORD)mode) ? JNI_TRUE : JNI_FALSE;
#else
    return JNI_FALSE;
#endif
}

JNIEXPORT jint JNICALL Java_org_codejive_miniterm_windows_WinConsoleNative_getConsoleOutputCP
  (JNIEnv *env, jclass cls)
{
#ifdef _WIN32
    return (jint)GetConsoleOutputCP();
#else
    return 65001;
#endif
}

JNIEXPORT jintArray JNICALL Java_org_codejive_miniterm_windows_WinConsoleNative_getConsoleSize
  (JNIEnv *env, jclass cls, jlong handle)
{
#ifdef _WIN32
    CONSOLE_SCREEN_BUFFER_INFO info;
    if (!GetConsoleScreenBufferInfo((HANDLE)(intptr_t)handle, &info))
        return NULL;
    jint size[2];
    size[0] = info.srWindow.Right  - info.srWindow.Left + 1;
    size[1] = info.srWindow.Bottom - info.srWindow.Top  + 1;
    jintArray result = (*env)->NewIntArray(env, 2);
    if (result == NULL) return NULL;
    (*env)->SetIntArrayRegion(env, result, 0, 2, size);
    return result;
#else
    return NULL;
#endif
}

JNIEXPORT jintArray JNICALL Java_org_codejive_miniterm_windows_WinConsoleNative_readConsoleInputEvent
  (JNIEnv *env, jclass cls, jlong handle)
{
#ifdef _WIN32
    INPUT_RECORD record;
    DWORD eventsRead;
    if (!ReadConsoleInputW((HANDLE)(intptr_t)handle, &record, 1, &eventsRead))
        return NULL;
    if (eventsRead == 0)
        return NULL;

    if (record.EventType == KEY_EVENT) {
        KEY_EVENT_RECORD *ke = &record.Event.KeyEvent;
        jint fields[6];
        fields[0] = 1;
        fields[1] = ke->bKeyDown ? 1 : 0;
        fields[2] = (jint)ke->wRepeatCount;
        fields[3] = (jint)ke->wVirtualKeyCode;
        fields[4] = (jint)ke->uChar.UnicodeChar;
        fields[5] = (jint)ke->dwControlKeyState;
        jintArray result = (*env)->NewIntArray(env, 6);
        if (result == NULL) return NULL;
        (*env)->SetIntArrayRegion(env, result, 0, 6, fields);
        return result;
    }

    if (record.EventType == WINDOW_BUFFER_SIZE_EVENT) {
        COORD size = record.Event.WindowBufferSizeEvent.dwSize;
        jint fields[3];
        fields[0] = 4;
        fields[1] = (jint)size.X;
        fields[2] = (jint)size.Y;
        jintArray result = (*env)->NewIntArray(env, 3);
        if (result == NULL) return NULL;
        (*env)->SetIntArrayRegion(env, result, 0, 3, fields);
        return result;
    }

    return NULL;
#else
    return NULL;
#endif
}

JNIEXPORT jboolean JNICALL Java_org_codejive_miniterm_windows_WinConsoleNative_writeConsole
  (JNIEnv *env, jclass cls, jlong handle, jcharArray buffer, jint length)
{
#ifdef _WIN32
    jchar *chars = (*env)->GetCharArrayElements(env, buffer, NULL);
    if (chars == NULL) return JNI_FALSE;
    DWORD offset = 0;
    while (offset < (DWORD)length) {
        DWORD written;
        if (!WriteConsoleW((HANDLE)(intptr_t)handle, chars + offset,
                           (DWORD)length - offset, &written, NULL) || written == 0)
            break;
        offset += written;
    }
    (*env)->ReleaseCharArrayElements(env, buffer, chars, JNI_ABORT);
    return offset == (DWORD)length ? JNI_TRUE : JNI_FALSE;
#else
    return JNI_FALSE;
#endif
}

JNIEXPORT jboolean JNICALL Java_org_codejive_miniterm_windows_WinConsoleNative_writeConsoleBytes
  (JNIEnv *env, jclass cls, jlong handle, jbyteArray buffer, jint offset, jint length)
{
#ifdef _WIN32
    jbyte *bytes = (*env)->GetByteArrayElements(env, buffer, NULL);
    if (bytes == NULL) return JNI_FALSE;
    DWORD total = 0;
    while (total < (DWORD)length) {
        DWORD written;
        if (!WriteFile((HANDLE)(intptr_t)handle, bytes + offset + total,
                       (DWORD)length - total, &written, NULL) || written == 0)
            break;
        total += written;
    }
    (*env)->ReleaseByteArrayElements(env, buffer, bytes, JNI_ABORT);
    return total == (DWORD)length ? JNI_TRUE : JNI_FALSE;
#else
    return JNI_FALSE;
#endif
}
