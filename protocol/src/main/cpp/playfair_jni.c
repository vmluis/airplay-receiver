/*
 * JNI bridge for the vendored playfair library (FairPlay v3 SAP key unwrap).
 * This only unwraps the AES-128 media key that the AirPlay sender transmits during
 * the SETUP handshake. It does not decrypt DRM protected media.
 */
#include <jni.h>
#include <string.h>

void playfair_decrypt(unsigned char* message3, unsigned char* cipherText, unsigned char* keyOut);

JNIEXPORT jbyteArray JNICALL
Java_com_airplay_tv_protocol_fairplay_PlayFair_nativeDecrypt(
        JNIEnv *env, jclass clazz, jbyteArray keyMessage, jbyteArray input) {
    (void) clazz;
    if (keyMessage == NULL || input == NULL) return NULL;
    if ((*env)->GetArrayLength(env, keyMessage) < 164) return NULL;
    if ((*env)->GetArrayLength(env, input) < 72) return NULL;

    unsigned char msg[164];
    unsigned char in[72];
    unsigned char out[16];
    memset(out, 0, sizeof(out));
    (*env)->GetByteArrayRegion(env, keyMessage, 0, 164, (jbyte *) msg);
    (*env)->GetByteArrayRegion(env, input, 0, 72, (jbyte *) in);
    playfair_decrypt(msg, in, out);

    jbyteArray result = (*env)->NewByteArray(env, 16);
    if (result == NULL) return NULL;
    (*env)->SetByteArrayRegion(env, result, 0, 16, (jbyte *) out);
    return result;
}
