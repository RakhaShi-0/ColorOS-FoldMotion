#![allow(non_snake_case)]
use std::os::raw::c_void;

#[inline(always)]
fn fast_log2(x: f32) -> f32 {
    if x <= 0.0 {
        return -126.0;
    }
    let vx = x.to_bits() as i32;
    let mx = f32::from_bits(((vx as u32) & 0x007F_FFFF) | 0x3F00_0000);
    let y = (vx as f32) * 1.192_092_9e-7;
    y - 124.225_52 - 1.498_030_3 * mx - 1.725_88 / (0.352_088_7 + mx)
}

#[inline(always)]
fn fast_pow2(p: f32) -> f32 {
    let offset = if p < 0.0 { 1.0 } else { 0.0 };
    let clipp = if p < -126.0 { -126.0 } else { p };
    let w = clipp as i32;
    let z = clipp - (w as f32) + offset;
    let v = ((1u32 << 23) as f32)
        * (clipp + 121.274_055 + 27.728_024 / (4.842_525_5 - z) - 1.490_129_1 * z);
    f32::from_bits((v as i32) as u32)
}

#[inline(always)]
fn fast_exp(p: f32) -> f32 {
    fast_pow2(1.442_695 * p)
}

#[inline(always)]
fn fast_pow(a: f32, b: f32) -> f32 {
    if a <= 0.0 {
        return 0.0;
    }
    fast_pow2(b * fast_log2(a))
}

#[inline(always)]
fn soft_cap(raw: f32, knee: f32, cap: f32) -> f32 {
    if raw <= 0.0 {
        0.0
    } else if raw <= knee {
        raw
    } else {
        let span = (cap - knee).max(0.01);
        knee + span * (1.0 - fast_exp(-(raw - knee) / span))
    }
}

#[inline(always)]
fn eval_bell(p: f32, is_open: bool, open_end_p: f32, uncurl_speed: f32) -> f32 {
    let pc = p.clamp(0.0, 1.0);
    let spd = uncurl_speed.clamp(0.15, 2.50);
    if is_open {
        // OPEN (iOS-like two-stage lift-off):
        // - Stage 1 (u <= delay): flat pre-launch lift-off so the icon pops off cleanly without sudden wrap/tilt
        // - Stage 2 (delay < u < peak): smooth C1 S-curve ramp into peak FoldMotion alongside emerging window
        // - Stage 3 (peak <= u < 1.0): smooth cosine uncurl into open_end_p
        let end_p = open_end_p.clamp(0.75, 0.99);
        let u = (pc / end_p).clamp(0.0, 1.0);
        let delay = 0.13;
        let peak = 0.40;
        if u <= delay || u >= 1.0 {
            0.0
        } else if u < peak {
            let k = (u - delay) / (peak - delay);
            k * k * (3.0 - 2.0 * k)
        } else {
            let k = (u - peak) / (1.0 - peak);
            let base = 0.5 * (1.0 + (k * std::f32::consts::PI).cos());
            fast_pow(base, 0.85 * spd).clamp(0.0, 1.0)
        }
    } else {
        // CLOSE / BACK-TO-HOME:
        // - Smooth C1 entry from p=0.985
        // - Uncurls flat cleanly by p=0.085 before handing off to the landing icon
        let u = ((pc - 0.085) / 0.900).clamp(0.0, 1.0);
        if u <= 0.0 || u >= 1.0 {
            0.0
        } else {
            let peak = 0.36;
            if u < peak {
                let k = u / peak;
                0.5 * (1.0 - (k * std::f32::consts::PI).cos())
            } else {
                let k = (u - peak) / (1.0 - peak);
                let base = 0.5 * (1.0 + (k * std::f32::consts::PI).cos());
                fast_pow(base, 1.30 * spd).clamp(0.0, 1.0)
            }
        }
    }
}

#[inline(always)]
fn warp_corner_eff(
    cx: f32,
    cy: f32,
    ix_eff: f32,
    iy_eff: f32,
    w: f32,
    clean_funnel: bool,
) -> (f32, f32) {
    let opp_x = 0.5 * (1.0 - cx * ix_eff);
    let near_x = 1.0 - opp_x;
    let ny_raw = 0.5 * (1.0 + cy * iy_eff);
    let near_y = fast_pow(ny_raw, 1.65);

    let (raw_dx, raw_dy) = if clean_funnel {
        (
            (0.98 * opp_x * near_y + 0.10 * near_x * near_y) * w,
            (0.07 * opp_x * near_y + 0.05 * near_x * near_y) * w,
        )
    } else {
        (
            (0.88 * opp_x * near_y + 0.08 * near_x * near_y) * w,
            (0.09 * opp_x * near_y + 0.05 * near_x * near_y) * w,
        )
    };

    let dx_in = soft_cap(raw_dx, 0.62, 1.04);
    let dy_in = soft_cap(raw_dy, 0.09, 0.20);

    (
        (cx - cx * dx_in).clamp(-1.0, 1.0),
        (cy - cy * dy_in).clamp(-1.0, 1.0),
    )
}

#[inline(always)]
fn lerp(a: f32, b: f32, t: f32) -> f32 {
    a + (b - a) * t
}

#[inline(always)]
fn signed_pow(v: f32, exp: f32) -> f32 {
    if v == 0.0 {
        0.0
    } else if exp == 0.5 {
        v.signum() * v.abs().sqrt()
    } else {
        v.signum() * fast_pow(v.abs(), exp)
    }
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativePackRotXY(
    _env: *mut c_void,
    _cls: *mut c_void,
    p: f32,
    card_cx: f32,
    card_cy: f32,
    screen_w: f32,
    screen_h: f32,
    is_open: i32,
    tilt_scale: f32,
    open_end_p: f32,
) -> i64 {
    if screen_w <= 1.0 || screen_h <= 1.0 {
        return 0;
    }
    let bell = eval_bell(p, is_open != 0, open_end_p, 1.0);
    let tilt_eff = soft_cap(tilt_scale.max(0.0), 1.0, 1.32);
    let wt = (bell * tilt_eff).clamp(0.0, 1.35);
    let nx = (((card_cx / screen_w) - 0.5) * 2.0).clamp(-1.0, 1.0);
    let ny = (((card_cy / screen_h) - 0.5) * 2.0).clamp(-1.0, 1.0);

    let rot_x = -signed_pow(ny, 0.45) * 22.5 * wt;
    let rot_y = -signed_pow(nx, 0.50) * 14.5 * wt;

    let lo = (rot_x.to_bits() as u64) & 0xFFFF_FFFF;
    let hi = (rot_y.to_bits() as u64) << 32;
    (lo | hi) as i64
}

static IDENTITY_WARP_24: [f32; 24] = [
    -1.0, 1.0, 1.0, 1.0, 1.0, -1.0, -1.0, -1.0,
    -1.0 / 3.0, 1.0, 1.0 / 3.0, 1.0,
    1.0, 1.0 / 3.0, 1.0, -1.0 / 3.0,
    1.0 / 3.0, -1.0, -1.0 / 3.0, -1.0,
    -1.0, -1.0 / 3.0, -1.0, 1.0 / 3.0,
];

#[inline(always)]
fn compute_warp_tilt_inner(
    p: f32,
    card_cx: f32,
    card_cy: f32,
    screen_w: f32,
    screen_h: f32,
    is_open: bool,
    weight: f32,
    tilt_scale: f32,
    warp_scale: f32,
    open_end_p: f32,
    uncurl_speed: f32,
    clean: bool,
    out: &mut [f32],
) -> (i32, f32) {
    let bell = eval_bell(p, is_open, open_end_p, uncurl_speed);
    let env_w = (bell * weight).clamp(0.0, 1.25);
    let nx = (((card_cx / screen_w) - 0.5) * 2.0).clamp(-1.0, 1.0);
    let ny = (((card_cy / screen_h) - 0.5) * 2.0).clamp(-1.0, 1.0);
    let r_edge = ((nx * nx + ny * ny) * 0.5).sqrt().clamp(0.0, 1.0);
    let edge_gain = 0.74 + 0.52 * fast_pow(r_edge, 0.85);
    let tilt_eff = soft_cap(tilt_scale.max(0.0), 1.0, 1.32);
    let warp_eff = soft_cap(warp_scale.max(0.0), 1.0, 1.72);
    let w_tilt = (env_w * tilt_eff).clamp(0.0, 1.35);
    let w_warp = (env_w * warp_eff * edge_gain).clamp(0.0, 1.85);
    let w_bez = soft_cap(w_warp, 1.0, 1.42);

    if w_tilt < 0.004 && w_warp < 0.004 {
        out[0] = 0.0;
        out[1] = 0.0;
        out[2..26].copy_from_slice(&IDENTITY_WARP_24);
        return (0, 0.0);
    }

    let ix = nx;
    let iy = -ny;
    let ix_eff = signed_pow(ix, 0.55);
    let iy_eff = signed_pow(iy, 0.65);

    out[0] = -signed_pow(ny, 0.45) * 22.5 * w_tilt;
    out[1] = -signed_pow(nx, 0.50) * 14.5 * w_tilt;

    let (tlx, tly) = warp_corner_eff(-1.0, 1.0, ix_eff, iy_eff, w_warp, clean);
    let (trx, try_) = warp_corner_eff(1.0, 1.0, ix_eff, iy_eff, w_warp, clean);
    let (brx, bry) = warp_corner_eff(1.0, -1.0, ix_eff, iy_eff, w_warp, clean);
    let (blx, bly) = warp_corner_eff(-1.0, -1.0, ix_eff, iy_eff, w_warp, clean);

    out[2] = tlx;
    out[3] = tly;
    out[4] = trx;
    out[5] = try_;
    out[6] = brx;
    out[7] = bry;
    out[8] = blx;
    out[9] = bly;

    let near_top = 0.5 * (1.0 + iy_eff);
    let near_bot = 0.5 * (1.0 - iy_eff);
    let far_right = 0.5 * (1.0 - ix_eff);
    let far_left = 0.5 * (1.0 + ix_eff);

    let (top_arch, bot_arch) = if clean {
        (
            (-0.015 * near_top - 0.010 * near_bot) * w_bez,
            (0.015 * near_bot + 0.010 * near_top) * w_bez,
        )
    } else {
        (
            (-0.030 * near_top - 0.012 * near_bot) * w_bez,
            (0.030 * near_bot + 0.012 * near_top) * w_bez,
        )
    };

    out[10] = lerp(tlx, trx, 1.0 / 3.0).clamp(-1.0, 1.0);
    out[11] = (lerp(tly, try_, 1.0 / 3.0) + top_arch * (0.4 + 0.6 * far_left)).clamp(-1.0, 1.0);
    out[12] = lerp(tlx, trx, 2.0 / 3.0).clamp(-1.0, 1.0);
    out[13] = (lerp(tly, try_, 2.0 / 3.0) + top_arch * (0.4 + 0.6 * far_right)).clamp(-1.0, 1.0);

    out[18] = lerp(brx, blx, 1.0 / 3.0).clamp(-1.0, 1.0);
    out[19] = (lerp(bry, bly, 1.0 / 3.0) + bot_arch * (0.4 + 0.6 * far_right)).clamp(-1.0, 1.0);
    out[20] = lerp(brx, blx, 2.0 / 3.0).clamp(-1.0, 1.0);
    out[21] = (lerp(bry, bly, 2.0 / 3.0) + bot_arch * (0.4 + 0.6 * far_left)).clamp(-1.0, 1.0);

    let c = w_bez.clamp(0.0, 1.0);
    let a_neck = lerp(1.0 / 3.0, 0.04, c);
    let a_sweep = lerp(2.0 / 3.0, 0.26, c);

    // Right edge (TR -> BR): stays near-straight when icon is on right, sweeps concave when icon is on left
    let r_st = lerp(trx, brx, 1.0 / 3.0);
    let r_sb = lerp(trx, brx, 2.0 / 3.0);
    let r_near = lerp(brx, trx, a_neck) * near_bot + lerp(trx, brx, a_neck) * near_top;
    let r_far = lerp(brx, trx, a_sweep) * near_bot + lerp(trx, brx, a_sweep) * near_top;
    out[14] = lerp(r_st, r_far * near_bot + r_near * near_top, far_right).clamp(-1.0, 1.0);
    out[15] = lerp(try_, bry, 1.0 / 3.0).clamp(-1.0, 1.0);
    out[16] = lerp(r_sb, r_near * near_bot + r_far * near_top, far_right).clamp(-1.0, 1.0);
    out[17] = lerp(try_, bry, 2.0 / 3.0).clamp(-1.0, 1.0);

    // Left edge (BL -> TL): sweeps concave from wide top-left down into bottom-left when icon is on right
    let l_st = lerp(tlx, blx, 1.0 / 3.0);
    let l_sb = lerp(tlx, blx, 2.0 / 3.0);
    let l_near = lerp(blx, tlx, a_neck) * near_bot + lerp(tlx, blx, a_neck) * near_top;
    let l_far = lerp(blx, tlx, a_sweep) * near_bot + lerp(tlx, blx, a_sweep) * near_top;
    out[22] = lerp(l_sb, l_near * near_bot + l_far * near_top, far_left).clamp(-1.0, 1.0);
    out[23] = lerp(bly, tly, 1.0 / 3.0).clamp(-1.0, 1.0);
    out[24] = lerp(l_st, l_far * near_bot + l_near * near_top, far_left).clamp(-1.0, 1.0);
    out[25] = lerp(bly, tly, 2.0 / 3.0).clamp(-1.0, 1.0);

    (1, env_w)
}

#[inline]
fn build_local_row_major_tilt_4x4(
    px: f32,
    py: f32,
    extent_w: f32,
    extent_h: f32,
    rot_x_deg: f32,
    rot_y_deg: f32,
    inv_d: f32,
    m: &mut [f32],
) {
    let (sx, cx) = rot_x_deg.to_radians().sin_cos();
    let (sy, cy) = rot_y_deg.to_radians().sin_cos();

    let r00 = cy;
    let r01 = sy * sx;
    let r02 = sy * cx;

    let r10 = 0.0f32;
    let r11 = cx;
    let r12 = -sx;

    let r20 = -sy;
    let r21 = cy * sx;
    let r22 = cy * cx;

    // Guarantee homogeneous w(x, y) = 1 + safe_inv_d * (r20*(x - px) + r21*(y - py)) >= 0.28
    // across all 4 corners of [0, extent_w] x [0, extent_h] so wide landscape surfaces
    // never cross the w <= 0 near-plane and clip half the window into transparency.
    let ew = extent_w.max(1.0);
    let eh = extent_h.max(1.0);
    let a = inv_d * r20;
    let b = inv_d * r21;
    let min_u = (a * (-px)).min(a * (ew - px)) + (b * (-py)).min(b * (eh - py));
    let safe_inv_d = if min_u < -0.72 {
        inv_d * (0.72 / (-min_u))
    } else {
        inv_d
    };

    let m00 = r00 + px * safe_inv_d * r20;
    let m01 = r01 + px * safe_inv_d * r21;
    let m02 = r02 + px * safe_inv_d * r22;
    m[0] = m00;
    m[1] = m01;
    m[2] = m02;
    m[3] = px - px * m00 - py * m01;

    let m10 = r10 + py * safe_inv_d * r20;
    let m11 = r11 + py * safe_inv_d * r21;
    let m12 = r12 + py * safe_inv_d * r22;
    m[4] = m10;
    m[5] = m11;
    m[6] = m12;
    m[7] = py - px * m10 - py * m11;

    m[8] = r20;
    m[9] = r21;
    m[10] = r22;
    m[11] = -px * r20 - py * r21;

    let m30 = safe_inv_d * r20;
    let m31 = safe_inv_d * r21;
    let m32 = safe_inv_d * r22;
    m[12] = m30;
    m[13] = m31;
    m[14] = m32;
    m[15] = 1.0 - px * m30 - py * m31;
}

/// Computes 3D tilt angles + 24-float OpenGL NDC Bezier suction-fold control points into `out26`.
#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeComputeWarpAndTilt(
    env: *mut c_void,
    _cls: *mut c_void,
    p: f32,
    card_cx: f32,
    card_cy: f32,
    screen_w: f32,
    screen_h: f32,
    is_open: i32,
    weight: f32,
    tilt_scale: f32,
    warp_scale: f32,
    open_end_p: f32,
    uncurl_speed: f32,
    clean_funnel: i32,
    out26_arr: *mut c_void,
) -> i32 {
    if screen_w <= 1.0 || screen_h <= 1.0 || out26_arr.is_null() {
        return 0;
    }
    let mut out = [0.0f32; 26];
    let (active, _) = compute_warp_tilt_inner(
        p,
        card_cx,
        card_cy,
        screen_w,
        screen_h,
        is_open != 0,
        weight,
        tilt_scale,
        warp_scale,
        open_end_p,
        uncurl_speed,
        clean_funnel != 0,
        &mut out,
    );

    type SetFloatArrayRegion =
        unsafe extern "C" fn(*mut c_void, *mut c_void, i32, i32, *const f32);

    unsafe {
        let vtable = *(env as *const *const *const c_void);
        let set_region: SetFloatArrayRegion = std::mem::transmute(*vtable.add(213));
        set_region(env, out26_arr, 0, 26, out.as_ptr());
    }
    active
}

/// Single-call native frame kernel: computes rotX/rotY (0..2), warp24 (2..26), 4x4 perspective matrix (26..42),
/// and bell*weight envelope (42) in one ARM64 NEON-optimized JNI pass.
#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeComputeFrame(
    env: *mut c_void,
    _cls: *mut c_void,
    p: f32,
    card_cx: f32,
    card_cy: f32,
    screen_w: f32,
    screen_h: f32,
    is_open: i32,
    weight: f32,
    tilt_scale: f32,
    warp_scale: f32,
    open_end_p: f32,
    uncurl_speed: f32,
    clean_funnel: i32,
    piv_x: f32,
    piv_y: f32,
    inv_d: f32,
    extent_w: f32,
    extent_h: f32,
    compute_m16: i32,
    out43_arr: *mut c_void,
) -> i32 {
    if screen_w <= 1.0 || screen_h <= 1.0 || out43_arr.is_null() {
        return 0;
    }
    let mut out43 = [0.0f32; 43];
    let (active, env_w) = compute_warp_tilt_inner(
        p,
        card_cx,
        card_cy,
        screen_w,
        screen_h,
        is_open != 0,
        weight,
        tilt_scale,
        warp_scale,
        open_end_p,
        uncurl_speed,
        clean_funnel != 0,
        &mut out43[0..26],
    );

    if active != 0 && compute_m16 != 0 {
        build_local_row_major_tilt_4x4(
            piv_x,
            piv_y,
            extent_w,
            extent_h,
            out43[0],
            out43[1],
            inv_d,
            &mut out43[26..42],
        );
    }
    out43[42] = env_w;

    type SetFloatArrayRegion =
        unsafe extern "C" fn(*mut c_void, *mut c_void, i32, i32, *const f32);

    unsafe {
        let vtable = *(env as *const *const *const c_void);
        let set_region: SetFloatArrayRegion = std::mem::transmute(*vtable.add(213));
        set_region(env, out43_arr, 0, 43, out43.as_ptr());
    }
    active
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeComputeIconCropH(
    _env: *mut c_void,
    _cls: *mut c_void,
    p: f32,
    width: i32,
    full_h: i32,
    open_end_p: f32,
) -> i32 {
    if width <= 0 || full_h <= width {
        return full_h;
    }
    let icon_box_h = ((width as f32) * 1.12).round() as i32;
    let end_morph_p = open_end_p.max(0.78);
    if p <= 0.06 {
        return full_h.min(icon_box_h);
    }
    if p >= end_morph_p {
        return full_h;
    }
    let u = (p - 0.06) / (end_morph_p - 0.06).max(0.20);
    let smooth = u * u * (3.0 - 2.0 * u);
    let ease = fast_pow(u, 1.15) * (0.85 + 0.15 * smooth);
    let h = ((icon_box_h as f32) + ((full_h - icon_box_h) as f32) * ease).round() as i32;
    full_h.min(h)
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeComputeIconCornerSync(
    env: *mut c_void,
    _cls: *mut c_void,
    p: f32,
    end_corner_p: f32,
    r: f32,
    target_r: f32,
    w0: f32,
    target_w: f32,
    out3_arr: *mut c_void,
) {
    if out3_arr.is_null() {
        return;
    }
    let k = (p / end_corner_p.max(0.01)).clamp(0.0, 1.0);
    let cos_base = 0.5f32 * (1.0f32 + (k * std::f32::consts::PI).cos());
    let u = fast_pow(cos_base, 0.72);
    let u_w = fast_pow(u, 0.65);
    let mut out = [0.0f32; 3];
    out[0] = if target_r > r { r + (target_r - r) * u } else { r };
    out[1] = w0 + (target_w - w0) * u_w;
    out[2] = u;
    unsafe {
        jni_set_float_array(env, out3_arr, 0, 3, out.as_ptr());
    }
}

use std::sync::atomic::{AtomicU8, AtomicUsize, Ordering};

#[repr(C)]
#[derive(Copy, Clone)]
union JValue {
    z: u8,
    i: i32,
    j: i64,
    f: f32,
    l: *mut c_void,
}

impl JValue {
    #[inline(always)]
    fn obj(v: *mut c_void) -> Self {
        let mut jv = JValue { j: 0 };
        jv.l = v;
        jv
    }
    #[inline(always)]
    fn flt(v: f32) -> Self {
        let mut jv = JValue { j: 0 };
        jv.f = v;
        jv
    }
    #[inline(always)]
    fn int(v: i32) -> Self {
        let mut jv = JValue { j: 0 };
        jv.i = v;
        jv
    }
    #[inline(always)]
    fn bool_(v: bool) -> Self {
        let mut jv = JValue { j: 0 };
        jv.z = if v { 1 } else { 0 };
        jv
    }
}

static MID_SET_MATRIX4X4: AtomicUsize = AtomicUsize::new(0);
static VOID_SET_MATRIX4X4: AtomicU8 = AtomicU8::new(1);
static MID_SET_WARP: AtomicUsize = AtomicUsize::new(0);
static VOID_SET_WARP: AtomicU8 = AtomicU8::new(1);
static MID_PROPS_CORNER3: AtomicUsize = AtomicUsize::new(0);
static VOID_PROPS_CORNER3: AtomicU8 = AtomicU8::new(1);
static MID_PROPS_ALPHA: AtomicUsize = AtomicUsize::new(0);
static VOID_PROPS_ALPHA: AtomicU8 = AtomicU8::new(1);
static FID_PROPS_OUTER: AtomicUsize = AtomicUsize::new(0);
static FID_TX_MTRANSACTION: AtomicUsize = AtomicUsize::new(0);

#[inline(always)]
unsafe fn jni_set_float_array(
    env: *mut c_void,
    arr: *mut c_void,
    start: i32,
    len: i32,
    ptr: *const f32,
) {
    type SetFloatArrayRegion =
        unsafe extern "C" fn(*mut c_void, *mut c_void, i32, i32, *const f32);
    let vtable = *(env as *const *const *const c_void);
    let f: SetFloatArrayRegion = std::mem::transmute(*vtable.add(213));
    f(env, arr, start, len, ptr);
}

#[inline(always)]
unsafe fn jni_from_reflected_method(env: *mut c_void, m: *mut c_void) -> usize {
    if m.is_null() {
        return 0;
    }
    type FromReflectedMethod = unsafe extern "C" fn(*mut c_void, *mut c_void) -> *mut c_void;
    let vtable = *(env as *const *const *const c_void);
    let f: FromReflectedMethod = std::mem::transmute(*vtable.add(7));
    f(env, m) as usize
}

#[inline(always)]
unsafe fn jni_from_reflected_field(env: *mut c_void, fld: *mut c_void) -> usize {
    if fld.is_null() {
        return 0;
    }
    type FromReflectedField = unsafe extern "C" fn(*mut c_void, *mut c_void) -> *mut c_void;
    let vtable = *(env as *const *const *const c_void);
    let f: FromReflectedField = std::mem::transmute(*vtable.add(8));
    f(env, fld) as usize
}

#[inline(always)]
unsafe fn jni_get_object_field(env: *mut c_void, obj: *mut c_void, fid: usize) -> *mut c_void {
    type GetObjectField =
        unsafe extern "C" fn(*mut c_void, *mut c_void, *mut c_void) -> *mut c_void;
    let vtable = *(env as *const *const *const c_void);
    let f: GetObjectField = std::mem::transmute(*vtable.add(95));
    f(env, obj, fid as *mut c_void)
}

#[inline(always)]
unsafe fn jni_delete_local_ref(env: *mut c_void, r: *mut c_void) {
    if r.is_null() {
        return;
    }
    type DeleteLocalRef = unsafe extern "C" fn(*mut c_void, *mut c_void);
    let vtable = *(env as *const *const *const c_void);
    let f: DeleteLocalRef = std::mem::transmute(*vtable.add(23));
    f(env, r);
}

#[inline(always)]
unsafe fn jni_check_clear_exception(env: *mut c_void) -> bool {
    type ExceptionCheck = unsafe extern "C" fn(*mut c_void) -> u8;
    type ExceptionClear = unsafe extern "C" fn(*mut c_void);
    let vtable = *(env as *const *const *const c_void);
    let check: ExceptionCheck = std::mem::transmute(*vtable.add(228));
    if check(env) != 0 {
        let clear: ExceptionClear = std::mem::transmute(*vtable.add(17));
        clear(env);
        true
    } else {
        false
    }
}

#[inline(always)]
unsafe fn jni_call_a(
    env: *mut c_void,
    obj: *mut c_void,
    mid: usize,
    is_void: bool,
    args: *const JValue,
) -> bool {
    let vtable = *(env as *const *const *const c_void);
    if is_void {
        type CallVoidMethodA =
            unsafe extern "C" fn(*mut c_void, *mut c_void, *mut c_void, *const JValue);
        let f: CallVoidMethodA = std::mem::transmute(*vtable.add(63));
        f(env, obj, mid as *mut c_void, args);
    } else {
        type CallObjectMethodA =
            unsafe extern "C" fn(*mut c_void, *mut c_void, *mut c_void, *const JValue) -> *mut c_void;
        let f: CallObjectMethodA = std::mem::transmute(*vtable.add(36));
        let res = f(env, obj, mid as *mut c_void, args);
        jni_delete_local_ref(env, res);
    }
    !jni_check_clear_exception(env)
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeRegisterHooks(
    env: *mut c_void,
    _cls: *mut c_void,
    m_set_m4x4: *mut c_void,
    void_m4x4: i32,
    m_set_warp: *mut c_void,
    void_warp: i32,
    f_props_outer: *mut c_void,
    f_tx_mtransaction: *mut c_void,
    m_props_corner3: *mut c_void,
    void_corner3: i32,
    m_props_alpha: *mut c_void,
    void_alpha: i32,
) {
    unsafe {
        if !m_set_m4x4.is_null() {
            MID_SET_MATRIX4X4.store(jni_from_reflected_method(env, m_set_m4x4), Ordering::Release);
            VOID_SET_MATRIX4X4.store(if void_m4x4 != 0 { 1 } else { 0 }, Ordering::Release);
        }
        if !m_set_warp.is_null() {
            MID_SET_WARP.store(jni_from_reflected_method(env, m_set_warp), Ordering::Release);
            VOID_SET_WARP.store(if void_warp != 0 { 1 } else { 0 }, Ordering::Release);
        }
        if !f_props_outer.is_null() {
            FID_PROPS_OUTER.store(jni_from_reflected_field(env, f_props_outer), Ordering::Release);
        }
        if !f_tx_mtransaction.is_null() {
            FID_TX_MTRANSACTION.store(jni_from_reflected_field(env, f_tx_mtransaction), Ordering::Release);
        }
        if !m_props_corner3.is_null() {
            MID_PROPS_CORNER3.store(jni_from_reflected_method(env, m_props_corner3), Ordering::Release);
            VOID_PROPS_CORNER3.store(if void_corner3 != 0 { 1 } else { 0 }, Ordering::Release);
        }
        if !m_props_alpha.is_null() {
            MID_PROPS_ALPHA.store(jni_from_reflected_method(env, m_props_alpha), Ordering::Release);
            VOID_PROPS_ALPHA.store(if void_alpha != 0 { 1 } else { 0 }, Ordering::Release);
        }
        let _ = jni_check_clear_exception(env);
    }
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeInvokeSetMatrix4x4(
    env: *mut c_void,
    _cls: *mut c_void,
    props: *mut c_void,
    m16_arr: *mut c_void,
) -> i32 {
    let mid = MID_SET_MATRIX4X4.load(Ordering::Acquire);
    if mid == 0 || props.is_null() || m16_arr.is_null() {
        return 0;
    }
    let is_void = VOID_SET_MATRIX4X4.load(Ordering::Acquire) != 0;
    let args = [JValue::obj(m16_arr)];
    unsafe {
        if jni_call_a(env, props, mid, is_void, args.as_ptr()) { 1 } else { -1 }
    }
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeInvokeSetWarp(
    env: *mut c_void,
    _cls: *mut c_void,
    tx_or_props: *mut c_void,
    from_props: i32,
    sc: *mut c_void,
    enable: i32,
    warp24_arr: *mut c_void,
) -> i32 {
    let mid = MID_SET_WARP.load(Ordering::Acquire);
    if mid == 0 || tx_or_props.is_null() || sc.is_null() || warp24_arr.is_null() {
        return 0;
    }
    let is_void = VOID_SET_WARP.load(Ordering::Acquire) != 0;
    unsafe {
        let mut temp_outer: *mut c_void = std::ptr::null_mut();
        let temp_tx: *mut c_void;
        let native_tx = if from_props != 0 {
            let fo = FID_PROPS_OUTER.load(Ordering::Acquire);
            let ft = FID_TX_MTRANSACTION.load(Ordering::Acquire);
            if fo == 0 || ft == 0 {
                return 0;
            }
            temp_outer = jni_get_object_field(env, tx_or_props, fo);
            if temp_outer.is_null() {
                return 0;
            }
            temp_tx = jni_get_object_field(env, temp_outer, ft);
            temp_tx
        } else {
            let ft = FID_TX_MTRANSACTION.load(Ordering::Acquire);
            if ft == 0 {
                return 0;
            }
            temp_tx = jni_get_object_field(env, tx_or_props, ft);
            temp_tx
        };
        let ok = if !native_tx.is_null() {
            let args = [
                JValue::obj(sc),
                JValue::bool_(enable != 0),
                JValue::obj(warp24_arr),
            ];
            jni_call_a(env, native_tx, mid, is_void, args.as_ptr())
        } else {
            true
        };
        jni_delete_local_ref(env, temp_tx);
        jni_delete_local_ref(env, temp_outer);
        if ok { 1 } else { -1 }
    }
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeInvokePropsAlpha(
    env: *mut c_void,
    _cls: *mut c_void,
    props: *mut c_void,
    alpha: f32,
) -> i32 {
    let mid = MID_PROPS_ALPHA.load(Ordering::Acquire);
    if mid == 0 || props.is_null() {
        return 0;
    }
    let is_void = VOID_PROPS_ALPHA.load(Ordering::Acquire) != 0;
    let args = [JValue::flt(alpha)];
    unsafe {
        if jni_call_a(env, props, mid, is_void, args.as_ptr()) { 1 } else { -1 }
    }
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeInvokePropsCorner3(
    env: *mut c_void,
    _cls: *mut c_void,
    props: *mut c_void,
    r: f32,
    w: f32,
    ver: i32,
) -> i32 {
    let mid = MID_PROPS_CORNER3.load(Ordering::Acquire);
    if mid == 0 || props.is_null() {
        return 0;
    }
    let is_void = VOID_PROPS_CORNER3.load(Ordering::Acquire) != 0;
    let args = [JValue::flt(r), JValue::flt(w), JValue::int(ver)];
    unsafe {
        if jni_call_a(env, props, mid, is_void, args.as_ptr()) { 1 } else { -1 }
    }
}

/// Single-call native compute + apply kernel:
/// - Computes rotX/Y, warp24, 4x4 perspective tilt matrix (with optional Y-scale K conjugation),
/// - Populates reusable m16_arr / warp24_arr directly (zero out43/System.arraycopy),
/// - Directly invokes props.setMatrix4x4 and tx.setWarpEffect via cached JNI jmethodIDs (zero Object[]/Method.invoke).
/// Return bitmask: 0=inactive, bit0=active(1), bit1=m4x4_err(2), bit2=warp_err(4)
#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeComputeAndApplyFrame(
    env: *mut c_void,
    _cls: *mut c_void,
    p: f32,
    card_cx: f32,
    card_cy: f32,
    screen_w: f32,
    screen_h: f32,
    is_open: i32,
    weight: f32,
    tilt_scale: f32,
    warp_scale: f32,
    open_end_p: f32,
    uncurl_speed: f32,
    clean_funnel: i32,
    piv_x: f32,
    piv_y: f32,
    inv_d: f32,
    extent_w: f32,
    extent_h: f32,
    k_scale: f32,
    conj_piv_y: f32,
    want_m16: i32,
    want_warp: i32,
    props: *mut c_void,
    tx_st_obj: *mut c_void,
    sc: *mut c_void,
    m16_arr: *mut c_void,
    warp24_arr: *mut c_void,
) -> i32 {
    if screen_w <= 1.0 || screen_h <= 1.0 {
        return 0;
    }
    let mut out26 = [0.0f32; 26];
    let (active, _) = compute_warp_tilt_inner(
        p,
        card_cx,
        card_cy,
        screen_w,
        screen_h,
        is_open != 0,
        weight,
        tilt_scale,
        if want_warp != 0 { warp_scale } else { 0.0 },
        open_end_p,
        uncurl_speed,
        clean_funnel != 0,
        &mut out26,
    );
    if active == 0 {
        return 0;
    }

    let mut status = 1i32;

    if want_m16 != 0 && !m16_arr.is_null() {
        let mut m = [0.0f32; 16];
        build_local_row_major_tilt_4x4(
            piv_x,
            piv_y,
            extent_w,
            extent_h,
            out26[0],
            out26[1],
            inv_d,
            &mut m,
        );
        if (k_scale - 1.0).abs() > 0.002 {
            let k = k_scale;
            let inv_k = 1.0 / k;
            let m0 = m[0];
            let m1 = m[1] * k;
            let m4 = m[4] * inv_k;
            let m5 = m[5];
            let m8 = m[8];
            let m9 = m[9] * k;
            let m12 = m[12];
            let m13 = m[13] * k;
            m[0] = m0;
            m[1] = m1;
            m[3] = piv_x - piv_x * m0 - conj_piv_y * m1;
            m[4] = m4;
            m[5] = m5;
            m[6] = m[6] * inv_k;
            m[7] = conj_piv_y - piv_x * m4 - conj_piv_y * m5;
            m[8] = m8;
            m[9] = m9;
            m[11] = -piv_x * m8 - conj_piv_y * m9;
            m[12] = m12;
            m[13] = m13;
            m[15] = 1.0 - piv_x * m12 - conj_piv_y * m13;
        }
        unsafe {
            jni_set_float_array(env, m16_arr, 0, 16, m.as_ptr());
            let mid = MID_SET_MATRIX4X4.load(Ordering::Acquire);
            if mid != 0 && !props.is_null() {
                let is_void = VOID_SET_MATRIX4X4.load(Ordering::Acquire) != 0;
                let args = [JValue::obj(m16_arr)];
                if !jni_call_a(env, props, mid, is_void, args.as_ptr()) {
                    status |= 2;
                }
            }
        }
    }

    if want_warp != 0 && !warp24_arr.is_null() && !sc.is_null() {
        unsafe {
            jni_set_float_array(env, warp24_arr, 0, 24, out26[2..26].as_ptr());
            let mid = MID_SET_WARP.load(Ordering::Acquire);
            if mid != 0 {
                let mut temp_outer: *mut c_void = std::ptr::null_mut();
                let mut temp_tx: *mut c_void = std::ptr::null_mut();
                let ft = FID_TX_MTRANSACTION.load(Ordering::Acquire);
                let native_tx = if !tx_st_obj.is_null() && ft != 0 {
                    temp_tx = jni_get_object_field(env, tx_st_obj, ft);
                    temp_tx
                } else if !props.is_null() && ft != 0 {
                    let fo = FID_PROPS_OUTER.load(Ordering::Acquire);
                    if fo != 0 {
                        temp_outer = jni_get_object_field(env, props, fo);
                        if !temp_outer.is_null() {
                            temp_tx = jni_get_object_field(env, temp_outer, ft);
                            temp_tx
                        } else {
                            std::ptr::null_mut()
                        }
                    } else {
                        std::ptr::null_mut()
                    }
                } else {
                    std::ptr::null_mut()
                };
                if !native_tx.is_null() {
                    let is_void = VOID_SET_WARP.load(Ordering::Acquire) != 0;
                    let args = [
                        JValue::obj(sc),
                        JValue::bool_(true),
                        JValue::obj(warp24_arr),
                    ];
                    if !jni_call_a(env, native_tx, mid, is_void, args.as_ptr()) {
                        status |= 4;
                    }
                }
                jni_delete_local_ref(env, temp_tx);
                jni_delete_local_ref(env, temp_outer);
            }
        }
    }

    status
}

