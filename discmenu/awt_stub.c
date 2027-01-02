/* SPDX-License-Identifier: GPL-2.0-only WITH Classpath-exception-2.0 (it stands in for a library of OpenJDK) */
/* From https://github.com/djnice/bdj-runtime-android, stub/awtstub.c */
/* empty initIDs of the AWT classes (libawt_xawt.so of a desktop JDK has them): libbluray runs AWT not headless, with its own BDToolkit / BDGraphicsEnvironment; no X11 here */
#include <jni.h>
JNIEXPORT void JNICALL Java_java_awt_AWTEvent_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_Button_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_Checkbox_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_Component_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_Container_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_Cursor_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_Dialog_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_Event_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_FileDialog_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_Frame_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_Insets_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_KeyboardFocusManager_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_MenuComponent_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_MenuItem_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_Menu_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_ScrollPane_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_Scrollbar_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_TextArea_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_TextField_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_TrayIcon_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_Window_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_event_InputEvent_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_event_KeyEvent_initIDs(JNIEnv *e, jclass c) { (void)e; (void)c; }
/* the other non-X11 natives of libawt_xawt that AWT itself calls: all void, their arguments unused */
JNIEXPORT void JNICALL Java_sun_awt_SunToolkit_closeSplashScreen(JNIEnv *e, jclass c) { (void)e; (void)c; }
JNIEXPORT void JNICALL Java_java_awt_AWTEvent_nativeSetSource(JNIEnv *e, jobject o, jobject p) { (void)e; (void)o; (void)p; }
JNIEXPORT void JNICALL Java_java_awt_Cursor_finalizeImpl(JNIEnv *e, jclass c, jlong d) { (void)e; (void)c; (void)d; }
