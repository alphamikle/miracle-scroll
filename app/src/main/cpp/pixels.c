#include <jni.h>
#include <arm_neon.h>
#include <stdint.h>

// Buffers are slices of locked MediaCodec image planes. Validate the last
// address with wide arithmetic before borrowing a pointer for this call.
static const uint8_t *plane(JNIEnv *env, jobject buf, int row, int step, int x, int y) {
    if (!buf || row <= 0 || (step != 1 && step != 2) || x < 0 || y < 0) return NULL;
    int64_t last = (int64_t)x * step;
    if (last >= row || (int64_t)y * row + last >= (*env)->GetDirectBufferCapacity(env, buf)) return NULL;
    return (*env)->GetDirectBufferAddress(env, buf);
}

JNIEXPORT jboolean JNICALL Java_app_miraclescroll_importflow_FramePixels_sample(
    JNIEnv *env, jobject self __attribute__((unused)), jobject buf, jint row,
    jint left, jint top, jint w, jint h, jbyteArray output) {
    if (left < 0 || top < 0 || left > 8192 || top > 8192 || w < 1 || w > 8192 ||
        h < 1 || h > 8192 || !output || (*env)->GetArrayLength(env, output) != 64*h) return JNI_FALSE;
    const uint8_t *src = plane(env, buf, row, 1, left+w-1, top+h-1);
    if (!src) return JNI_FALSE;
    int offsets[64];
    for (int x=0; x<64; x++) offsets[x] = left + (2*x+1)*w/128;
    jbyte *out = (*env)->GetPrimitiveArrayCritical(env, output, NULL);
    if (!out) return JNI_FALSE;
    for (int y=0; y<h; y++) {
        const uint8_t *line = src + (int64_t)(top+y)*row;
        for (int x=0; x<64; x++) out[64*y+x] = (jbyte)line[offsets[x]];
    }
    (*env)->ReleasePrimitiveArrayCritical(env, output, out, 0);
    return JNI_TRUE;
}

static inline uint8_t clamp8(int value) {
    return value < 0 ? 0 : value > 255 ? 255 : (uint8_t)value;
}

static inline int16x8_t centered(uint8x8_t data, int16_t bias) {
    return vsubq_s16(vreinterpretq_s16_u16(vmovl_u8(data)), vdupq_n_s16(bias));
}

// Four pixels per vector. Use the exact integer matrix of the Kotlin fallback,
// including the rounding bias before the signed shift.
static inline uint8x8_t channel(int16x8_t y, int16x8_t u, int16x8_t v, int scale, int cu, int cv) {
    int32x4_t lo = vmull_n_s16(vget_low_s16(y), scale);
    int32x4_t hi = vmull_high_n_s16(y, scale);
    lo = vmlal_n_s16(lo, vget_low_s16(u), cu);
    hi = vmlal_high_n_s16(hi, u, cu);
    lo = vmlal_n_s16(lo, vget_low_s16(v), cv);
    hi = vmlal_high_n_s16(hi, v, cv);
    return vqmovun_s16(vcombine_s16(vrshrn_n_s32(lo,8), vrshrn_n_s32(hi,8)));
}

JNIEXPORT jboolean JNICALL Java_app_miraclescroll_importflow_FramePixels_convert(
    JNIEnv *env, jobject self __attribute__((unused)), jobject ybuf, jint yr,
    jobject ubuf, jint ur, jint us, jobject vbuf, jint vr, jint vs,
    jint x0, jint y0, jint w, jint h, jboolean full, jboolean hd, jintArray output, jint offset) {
    if (x0 < 0 || y0 < 0 || x0 > 16384 || y0 > 16384 || w < 1 || w > 8192 ||
        h < 1 || h > 8192 || offset < 0 || !output || w*h > 524288 ||
        offset > (*env)->GetArrayLength(env, output) - w*h) return JNI_FALSE;
    const int right=x0+w, last=y0+h-1;
    const uint8_t *yp=plane(env,ybuf,yr,1,right-1,last);
    const uint8_t *up=plane(env,ubuf,ur,us,(right-1)/2,last/2);
    const uint8_t *vp=plane(env,vbuf,vr,vs,(right-1)/2,last/2);
    if (!yp || !up || !vp) return JNI_FALSE;
    const int scale=full?256:298, bias=full?0:16;
    const int rv=hd?(full?403:459):(full?359:409), gu=hd?(full?48:55):(full?88:100);
    const int gv=hd?(full?120:136):(full?183:208), bu=hd?(full?475:541):(full?454:516);
    jint *out=(*env)->GetPrimitiveArrayCritical(env,output,NULL);
    if (!out) return JNI_FALSE;
    for (int y=y0; y<=last; ++y) {
        const uint8_t *luma=yp+(int64_t)y*yr, *u=up+(int64_t)(y/2)*ur, *v=vp+(int64_t)(y/2)*vr;
        jint *dst=out+offset+(y-y0)*w;
        int x=x0;
        while (x<right) {
            // Leave an extra chroma sample for interleaved UV: a lane load
            // also reads the interleaved byte after its final sample.
            if (!(x&1) && x+16<right) {
                const uint8_t *pu=u+(x/2)*us, *pv=v+(x/2)*vs;
                int16x8_t a=centered(us==1?vld1_u8(pu):vld2_u8(pu).val[0],128);
                int16x8_t b=centered(vs==1?vld1_u8(pv):vld2_u8(pv).val[0],128);
                for (int k=0;k<2;++k) {
                    int16x8_t l=centered(vld1_u8(luma+x),bias);
                    int16x8_t cb=k?vzip2q_s16(a,a):vzip1q_s16(a,a);
                    int16x8_t cr=k?vzip2q_s16(b,b):vzip1q_s16(b,b);
                    uint8x8x4_t bgra={{channel(l,cb,cr,scale,bu,0),channel(l,cb,cr,scale,-gu,-gv),
                                      channel(l,cb,cr,scale,0,rv),vdup_n_u8(255)}};
                    vst4_u8((uint8_t *)(dst+(x-x0)),bgra);
                    x+=8;
                }
            } else {
                int l=(luma[x]-bias)*scale+128, cb=u[(x/2)*us]-128, cr=v[(x/2)*vs]-128;
                dst[x-x0]=0xff000000u | (clamp8((l+rv*cr)>>8)<<16) |
                    (clamp8((l-gu*cb-gv*cr)>>8)<<8) | clamp8((l+bu*cb)>>8);
                x++;
            }
        }
    }
    (*env)->ReleasePrimitiveArrayCritical(env,output,out,0);
    return JNI_TRUE;
}
