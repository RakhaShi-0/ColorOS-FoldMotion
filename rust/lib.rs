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
        // - Uncurls gradually after window despawn (~p=0.24) all the way down to p=0.020
        //   so the closing icon glides naturally from tilted/warped to upright on landing.
        let u = ((pc - 0.020) / 0.965).clamp(0.0, 1.0);
        if u <= 0.0 || u >= 1.0 {
            0.0
        } else {
            let peak = 0.30;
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

#[inline]
fn warp_is_nontrivial(warp24: &[f32; 24]) -> bool {
    let mut i = 0usize;
    while i < 24 {
        if (warp24[i] - IDENTITY_WARP_24[i]).abs() >= 0.004 {
            return true;
        }
        i += 1;
    }
    false
}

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
    out[0] = r + (target_r - r) * u;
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

// ============================================================================
// Direct libgui.so / ASurfaceTransaction Native Engine & 64-Slot Slabs
// ============================================================================

use std::sync::{Mutex, OnceLock};

pub const KIND_WIN: u8 = 1;
pub const KIND_ICON: u8 = 2;

pub const CAP_MAT44: i32 = 1 << 0;
pub const CAP_WARP: i32 = 1 << 1;
pub const CAP_CORNER_EXT: i32 = 1 << 2;
pub const CAP_CORNER: i32 = 1 << 3;
pub const CAP_ALPHA: i32 = 1 << 4;
pub const CAP_MATRIX: i32 = 1 << 5;
pub const CAP_POS: i32 = 1 << 6;
pub const CAP_CROP: i32 = 1 << 7;
pub const CAP_TX_POOL: i32 = 1 << 8;
pub const CAP_REPARENT: i32 = 1 << 9;
pub const CAP_LAYER: i32 = 1 << 10;

pub const RES_TILTED: i32 = 1 << 0;
pub const RES_WARPED: i32 = 1 << 1;
pub const RES_DIRECT_USED: i32 = 1 << 2;

#[repr(C)]
#[derive(Copy, Clone, Debug)]
pub struct WarpEffect {
    pub enable: u8,
    pub _pad: [u8; 3],
    pub points: [f32; 24],
}

impl Default for WarpEffect {
    fn default() -> Self {
        Self {
            enable: 0,
            _pad: [0; 3],
            points: IDENTITY_WARP_24,
        }
    }
}

#[repr(C)]
#[derive(Copy, Clone, Default, Debug)]
pub struct GuiRect {
    pub left: i32,
    pub top: i32,
    pub right: i32,
    pub bottom: i32,
}

type FnScAcquire = unsafe extern "C" fn(*mut c_void);
type FnScRelease = unsafe extern "C" fn(*mut c_void);
type FnTxCreate = unsafe extern "C" fn() -> *mut c_void;
type FnTxApply = unsafe extern "C" fn(*mut c_void);
type FnTxSetVis = unsafe extern "C" fn(*mut c_void, *mut c_void, i8);

type FnGuiSetMat4x4 =
    unsafe extern "C" fn(*mut c_void, *const *mut c_void, *const [f32; 16]) -> *mut c_void;
type FnGuiSetWarp =
    unsafe extern "C" fn(*mut c_void, *const *mut c_void, *const WarpEffect) -> *mut c_void;
type FnGuiSetCornerExt =
    unsafe extern "C" fn(*mut c_void, *const *mut c_void, f32, f32, i32) -> *mut c_void;
type FnGuiSetCorner = unsafe extern "C" fn(*mut c_void, *const *mut c_void, f32) -> *mut c_void;
type FnGuiSetAlpha = unsafe extern "C" fn(*mut c_void, *const *mut c_void, f32) -> *mut c_void;
type FnGuiSetMatrix =
    unsafe extern "C" fn(*mut c_void, *const *mut c_void, f32, f32, f32, f32) -> *mut c_void;
type FnGuiSetPos = unsafe extern "C" fn(*mut c_void, *const *mut c_void, f32, f32) -> *mut c_void;
type FnGuiSetCrop =
    unsafe extern "C" fn(*mut c_void, *const *mut c_void, *const GuiRect) -> *mut c_void;
type FnGuiReparent =
    unsafe extern "C" fn(*mut c_void, *const *mut c_void, *const *mut c_void) -> *mut c_void;
type FnGuiSetLayer = unsafe extern "C" fn(*mut c_void, *const *mut c_void, i32) -> *mut c_void;
type FnGuiShowHide = unsafe extern "C" fn(*mut c_void, *const *mut c_void) -> *mut c_void;

struct NativeGuiApi {
    caps: i32,
    sc_acquire: Option<FnScAcquire>,
    sc_release: Option<FnScRelease>,
    tx_create: Option<FnTxCreate>,
    tx_apply: Option<FnTxApply>,
    tx_set_vis: Option<FnTxSetVis>,
    gui_set_m4x4: Option<FnGuiSetMat4x4>,
    gui_set_warp: Option<FnGuiSetWarp>,
    gui_set_corner_ext: Option<FnGuiSetCornerExt>,
    gui_set_corner: Option<FnGuiSetCorner>,
    gui_set_alpha: Option<FnGuiSetAlpha>,
    gui_set_matrix: Option<FnGuiSetMatrix>,
    gui_set_pos: Option<FnGuiSetPos>,
    gui_set_crop: Option<FnGuiSetCrop>,
    gui_reparent: Option<FnGuiReparent>,
    gui_set_layer: Option<FnGuiSetLayer>,
    gui_show: Option<FnGuiShowHide>,
    gui_hide: Option<FnGuiShowHide>,
}

static NATIVE_GUI_API: OnceLock<NativeGuiApi> = OnceLock::new();
static POOLED_TX: Mutex<usize> = Mutex::new(0);

extern "C" {
    fn dlopen(filename: *const u8, flags: i32) -> *mut c_void;
    fn dlsym(handle: *mut c_void, symbol: *const u8) -> *mut c_void;
    fn dl_iterate_phdr(
        callback: extern "C" fn(*mut DlPhdrInfo, usize, *mut c_void) -> i32,
        data: *mut c_void,
    ) -> i32;
}

const RTLD_NOW: i32 = 2;
const RTLD_NOLOAD: i32 = 4;

#[repr(C)]
struct DlPhdrInfo {
    dlpi_addr: usize,
    dlpi_name: *const u8,
    dlpi_phdr: *const Elf64Phdr,
    dlpi_phnum: u16,
}

#[repr(C)]
struct Elf64Phdr {
    p_type: u32,
    p_flags: u32,
    p_offset: u64,
    p_vaddr: u64,
    p_paddr: u64,
    p_filesz: u64,
    p_memsz: u64,
    p_align: u64,
}

#[repr(C)]
struct Elf64Dyn {
    d_tag: i64,
    d_val: u64,
}

#[repr(C)]
struct Elf64Sym {
    st_name: u32,
    st_info: u8,
    st_other: u8,
    st_shndx: u16,
    st_value: u64,
    st_size: u64,
}

#[derive(Default)]
struct ElfDynamicView {
    base: usize,
    symtab: usize,
    strtab: usize,
    strsz: usize,
    gnu_hash: usize,
}

#[inline]
unsafe fn cstr_ends_with(ptr: *const u8, suffix: &[u8]) -> bool {
    if ptr.is_null() {
        return false;
    }
    let mut len = 0usize;
    while len < 512 && *ptr.add(len) != 0 {
        len += 1;
    }
    if len < suffix.len() {
        return false;
    }
    let slice = std::slice::from_raw_parts(ptr.add(len - suffix.len()), suffix.len());
    slice == suffix
}

#[inline]
fn resolve_elf_ptr(base: usize, raw: u64) -> usize {
    if raw == 0 {
        return 0;
    }
    let v = raw as usize;
    if v >= base && base > 0 {
        v
    } else {
        base.wrapping_add(v)
    }
}

extern "C" fn find_libgui_phdr_cb(
    info: *mut DlPhdrInfo,
    _size: usize,
    data: *mut c_void,
) -> i32 {
    unsafe {
        if info.is_null() || data.is_null() {
            return 0;
        }
        let inf = &*info;
        if !cstr_ends_with(inf.dlpi_name, b"/libgui.so") {
            let name_ptr = inf.dlpi_name;
            if name_ptr.is_null() {
                return 0;
            }
            let mut len = 0usize;
            while *name_ptr.add(len) != 0 && len < 256 {
                len += 1;
            }
            let bytes = std::slice::from_raw_parts(name_ptr as *const u8, len);
            if bytes != b"libgui.so" {
                return 0;
            }
        }
        if inf.dlpi_phdr.is_null() {
            return 0;
        }
        let phdrs = std::slice::from_raw_parts(inf.dlpi_phdr, inf.dlpi_phnum as usize);
        for ph in phdrs {
            if ph.p_type == 2 {
                // PT_DYNAMIC = 2
                let dyn_ptr = inf.dlpi_addr.wrapping_add(ph.p_vaddr as usize) as *const Elf64Dyn;
                let mut symtab_raw = 0u64;
                let mut strtab_raw = 0u64;
                let mut strsz = 0usize;
                let mut gnu_hash_raw = 0u64;
                let mut idx = 0usize;
                while idx < 256 {
                    let entry = &*dyn_ptr.add(idx);
                    match entry.d_tag {
                        0 => break,                  // DT_NULL
                        5 => strtab_raw = entry.d_val, // DT_STRTAB
                        6 => symtab_raw = entry.d_val, // DT_SYMTAB
                        10 => strsz = entry.d_val as usize, // DT_STRSZ
                        0x6ffffef5 => gnu_hash_raw = entry.d_val, // DT_GNU_HASH
                        _ => {}
                    }
                    idx += 1;
                }
                if symtab_raw != 0 && strtab_raw != 0 && gnu_hash_raw != 0 {
                    let out = &mut *(data as *mut ElfDynamicView);
                    out.base = inf.dlpi_addr;
                    out.symtab = resolve_elf_ptr(inf.dlpi_addr, symtab_raw);
                    out.strtab = resolve_elf_ptr(inf.dlpi_addr, strtab_raw);
                    out.strsz = strsz;
                    out.gnu_hash = resolve_elf_ptr(inf.dlpi_addr, gnu_hash_raw);
                    return 1;
                }
            }
        }
        0
    }
}

#[inline]
fn gnu_hash_bytes(s: &[u8]) -> u32 {
    let mut h: u32 = 5381;
    for &b in s {
        h = h.wrapping_mul(33).wrapping_add(b as u32);
    }
    h
}

unsafe fn lookup_gnu_hash(view: &ElfDynamicView, sym_no_nul: &[u8]) -> *const c_void {
    if view.gnu_hash == 0 || view.symtab == 0 || view.strtab == 0 {
        return std::ptr::null();
    }
    let hdr = view.gnu_hash as *const u32;
    let nbuckets = *hdr.add(0) as usize;
    let symoffset = *hdr.add(1) as usize;
    let bloom_size = *hdr.add(2) as usize;
    if nbuckets == 0 || bloom_size == 0 {
        return std::ptr::null();
    }
    let bloom = (view.gnu_hash + 16) as *const u64;
    let buckets = bloom.add(bloom_size) as *const u32;
    let chains = buckets.add(nbuckets);

    let h = gnu_hash_bytes(sym_no_nul);
    let bucket_idx = (h as usize) % nbuckets;
    let mut sym_idx = *buckets.add(bucket_idx) as usize;
    if sym_idx < symoffset {
        return std::ptr::null();
    }
    let target_hash = h & !1;
    let mut guard = 0usize;
    loop {
        if guard > 4096 {
            return std::ptr::null();
        }
        guard += 1;
        let chain_val = *chains.add(sym_idx - symoffset);
        if (chain_val & !1) == target_hash {
            let sym = &*(view.symtab as *const Elf64Sym).add(sym_idx);
            let name_off = sym.st_name as usize;
            if (view.strsz == 0 || name_off + sym_no_nul.len() < view.strsz)
                && sym.st_shndx != 0
                && sym.st_value != 0
            {
                let name_ptr = (view.strtab + name_off) as *const u8;
                let cand = std::slice::from_raw_parts(name_ptr, sym_no_nul.len());
                if cand == sym_no_nul && *name_ptr.add(sym_no_nul.len()) == 0 {
                    return view.base.wrapping_add(sym.st_value as usize) as *const c_void;
                }
            }
        }
        if (chain_val & 1) != 0 {
            break;
        }
        sym_idx += 1;
    }
    std::ptr::null()
}

unsafe fn resolve_sym(
    handle: *mut c_void,
    elf_view: Option<&ElfDynamicView>,
    nul_terminated: &[u8],
) -> *const c_void {
    if !handle.is_null() {
        let p = dlsym(handle, nul_terminated.as_ptr());
        if !p.is_null() {
            return p;
        }
    }
    if let Some(v) = elf_view {
        let no_nul = &nul_terminated[..nul_terminated.len().saturating_sub(1)];
        return lookup_gnu_hash(v, no_nul);
    }
    std::ptr::null()
}

fn init_native_gui_api() -> &'static NativeGuiApi {
    NATIVE_GUI_API.get_or_init(|| unsafe {
        let h_android = dlopen(b"libandroid.so\0".as_ptr(), RTLD_NOW | RTLD_NOLOAD);
        let h_gui = dlopen(b"libgui.so\0".as_ptr(), RTLD_NOW | RTLD_NOLOAD);
        let mut elf_view = ElfDynamicView::default();
        let has_elf = if h_gui.is_null() {
            dl_iterate_phdr(find_libgui_phdr_cb, &mut elf_view as *mut ElfDynamicView as *mut c_void) != 0
        } else {
            false
        };
        let view_ref = if has_elf { Some(&elf_view) } else { None };

        macro_rules! opt_fn {
            ($h:expr, $view:expr, $sym:expr, $ty:ty) => {{
                let p = resolve_sym($h, $view, $sym);
                if p.is_null() { None } else { Some(std::mem::transmute::<*const c_void, $ty>(p)) }
            }};
        }

        let sc_acquire = opt_fn!(h_android, None, b"ASurfaceControl_acquire\0", FnScAcquire);
        let sc_release = opt_fn!(h_android, None, b"ASurfaceControl_release\0", FnScRelease);
        let tx_create = opt_fn!(h_android, None, b"ASurfaceTransaction_create\0", FnTxCreate);
        let tx_apply = opt_fn!(h_android, None, b"ASurfaceTransaction_apply\0", FnTxApply);
        let tx_set_vis = opt_fn!(h_android, None, b"ASurfaceTransaction_setVisibility\0", FnTxSetVis);

        let has_sc_ref = sc_acquire.is_some() && sc_release.is_some();

        let gui_set_m4x4 = if has_sc_ref {
            opt_fn!(h_gui, view_ref, b"_ZN7android21SurfaceComposerClient11Transaction12setMatrix4x4ERKNS_2spINS_14SurfaceControlEEERKNS_7details6TMat44IfEE\0", FnGuiSetMat4x4)
        } else { None };
        let gui_set_warp = if has_sc_ref {
            opt_fn!(h_gui, view_ref, b"_ZN7android21SurfaceComposerClient11Transaction13setWarpEffectERKNS_2spINS_14SurfaceControlEEERKNS_10WarpEffectE\0", FnGuiSetWarp)
        } else { None };
        let gui_set_corner_ext = if has_sc_ref {
            opt_fn!(h_gui, view_ref, b"_ZN7android21SurfaceComposerClient11Transaction18setCornerRadiusExtERKNS_2spINS_14SurfaceControlEEEffi\0", FnGuiSetCornerExt)
        } else { None };
        let gui_set_corner = if has_sc_ref {
            opt_fn!(h_gui, view_ref, b"_ZN7android21SurfaceComposerClient11Transaction15setCornerRadiusERKNS_2spINS_14SurfaceControlEEEf\0", FnGuiSetCorner)
        } else { None };
        let gui_set_alpha = if has_sc_ref {
            opt_fn!(h_gui, view_ref, b"_ZN7android21SurfaceComposerClient11Transaction8setAlphaERKNS_2spINS_14SurfaceControlEEEf\0", FnGuiSetAlpha)
        } else { None };
        let gui_set_matrix = if has_sc_ref {
            opt_fn!(h_gui, view_ref, b"_ZN7android21SurfaceComposerClient11Transaction9setMatrixERKNS_2spINS_14SurfaceControlEEEffff\0", FnGuiSetMatrix)
        } else { None };
        let gui_set_pos = if has_sc_ref {
            opt_fn!(h_gui, view_ref, b"_ZN7android21SurfaceComposerClient11Transaction11setPositionERKNS_2spINS_14SurfaceControlEEEff\0", FnGuiSetPos)
        } else { None };
        let gui_set_crop = if has_sc_ref {
            opt_fn!(h_gui, view_ref, b"_ZN7android21SurfaceComposerClient11Transaction7setCropERKNS_2spINS_14SurfaceControlEEERKNS_4RectE\0", FnGuiSetCrop)
        } else { None };
        let gui_reparent = if has_sc_ref {
            opt_fn!(h_gui, view_ref, b"_ZN7android21SurfaceComposerClient11Transaction8reparentERKNS_2spINS_14SurfaceControlEEES6_\0", FnGuiReparent)
        } else { None };
        let gui_set_layer = if has_sc_ref {
            opt_fn!(h_gui, view_ref, b"_ZN7android21SurfaceComposerClient11Transaction8setLayerERKNS_2spINS_14SurfaceControlEEEi\0", FnGuiSetLayer)
        } else { None };
        let gui_show = if has_sc_ref {
            opt_fn!(h_gui, view_ref, b"_ZN7android21SurfaceComposerClient11Transaction4showERKNS_2spINS_14SurfaceControlEEE\0", FnGuiShowHide)
        } else { None };
        let gui_hide = if has_sc_ref {
            opt_fn!(h_gui, view_ref, b"_ZN7android21SurfaceComposerClient11Transaction4hideERKNS_2spINS_14SurfaceControlEEE\0", FnGuiShowHide)
        } else { None };

        let mut caps = 0i32;
        if gui_set_m4x4.is_some() { caps |= CAP_MAT44; }
        if gui_set_warp.is_some() { caps |= CAP_WARP; }
        if gui_set_corner_ext.is_some() { caps |= CAP_CORNER_EXT; }
        if gui_set_corner.is_some() { caps |= CAP_CORNER; }
        if gui_set_alpha.is_some() { caps |= CAP_ALPHA; }
        if gui_set_matrix.is_some() { caps |= CAP_MATRIX; }
        if gui_set_pos.is_some() { caps |= CAP_POS; }
        if gui_set_crop.is_some() { caps |= CAP_CROP; }
        if has_sc_ref && tx_create.is_some() && tx_apply.is_some() && gui_set_corner.is_some() && gui_set_alpha.is_some() {
            caps |= CAP_TX_POOL;
        }
        if gui_reparent.is_some() { caps |= CAP_REPARENT; }
        if gui_set_layer.is_some() { caps |= CAP_LAYER; }

        NativeGuiApi {
            caps,
            sc_acquire,
            sc_release,
            tx_create,
            tx_apply,
            tx_set_vis,
            gui_set_m4x4,
            gui_set_warp,
            gui_set_corner_ext,
            gui_set_corner,
            gui_set_alpha,
            gui_set_matrix,
            gui_set_pos,
            gui_set_crop,
            gui_reparent,
            gui_set_layer,
            gui_show,
            gui_hide,
        }
    })
}

#[inline(always)]
unsafe fn with_acquired_sc<F>(api: &NativeGuiApi, sc_ptr: i64, f: F) -> bool
where
    F: FnOnce(*const *mut c_void),
{
    if sc_ptr == 0 {
        return false;
    }
    let (Some(acq), Some(rel)) = (api.sc_acquire, api.sc_release) else {
        return false;
    };
    let raw = sc_ptr as usize as *mut c_void;
    acq(raw);
    f(&raw as *const *mut c_void);
    rel(raw);
    true
}

#[inline(always)]
pub fn direct_apply_alpha(tx_ptr: i64, sc_ptr: i64, alpha: f32) -> i32 {
    if tx_ptr == 0 || sc_ptr == 0 {
        return 0;
    }
    let api = init_native_gui_api();
    let Some(func) = api.gui_set_alpha else { return 0; };
    let tx = tx_ptr as usize as *mut c_void;
    unsafe {
        if with_acquired_sc(api, sc_ptr, |sp| {
            let _ = func(tx, sp, alpha);
        }) {
            1
        } else {
            0
        }
    }
}

#[inline(always)]
pub fn direct_apply_corner(tx_ptr: i64, sc_ptr: i64, r: f32, w: f32, ver: i32, use_ext: bool) -> i32 {
    if tx_ptr == 0 || sc_ptr == 0 {
        return 0;
    }
    let api = init_native_gui_api();
    let tx = tx_ptr as usize as *mut c_void;
    unsafe {
        if use_ext {
            if let Some(func) = api.gui_set_corner_ext {
                if with_acquired_sc(api, sc_ptr, |sp| {
                    let _ = func(tx, sp, r, w, ver);
                }) {
                    return 1;
                }
            }
        }
        if let Some(func) = api.gui_set_corner {
            if with_acquired_sc(api, sc_ptr, |sp| {
                let _ = func(tx, sp, r);
            }) {
                return 1;
            }
        }
    }
    0
}

#[inline(always)]
pub fn direct_apply_matrix_pos(
    tx_ptr: i64,
    sc_ptr: i64,
    dsdx: f32,
    dtdx: f32,
    dtdy: f32,
    dsdy: f32,
    px: f32,
    py: f32,
) -> i32 {
    if tx_ptr == 0 || sc_ptr == 0 {
        return 0;
    }
    let api = init_native_gui_api();
    let (Some(f_mat), Some(f_pos)) = (api.gui_set_matrix, api.gui_set_pos) else { return 0; };
    let tx = tx_ptr as usize as *mut c_void;
    unsafe {
        if with_acquired_sc(api, sc_ptr, |sp| {
            let _ = f_mat(tx, sp, dsdx, dtdx, dtdy, dsdy);
            let _ = f_pos(tx, sp, px, py);
        }) {
            1
        } else {
            0
        }
    }
}

#[inline(always)]
pub fn direct_apply_crop(tx_ptr: i64, sc_ptr: i64, l: i32, t: i32, r: i32, b: i32) -> i32 {
    if tx_ptr == 0 || sc_ptr == 0 {
        return 0;
    }
    let api = init_native_gui_api();
    let Some(f_crop) = api.gui_set_crop else { return 0; };
    let tx = tx_ptr as usize as *mut c_void;
    let rect = GuiRect { left: l, top: t, right: r, bottom: b };
    unsafe {
        if with_acquired_sc(api, sc_ptr, |sp| {
            let _ = f_crop(tx, sp, &rect as *const GuiRect);
        }) {
            1
        } else {
            0
        }
    }
}

pub fn direct_apply_reset(tx_ptr: i64, sc_ptr: i64, reset_tilt: bool, reset_warp: bool) -> i32 {
    if tx_ptr == 0 || sc_ptr == 0 || (!reset_tilt && !reset_warp) {
        return 0;
    }
    let api = init_native_gui_api();
    let tx = tx_ptr as usize as *mut c_void;
    let mut done = 0i32;
    unsafe {
        let _ = with_acquired_sc(api, sc_ptr, |sp| {
            if reset_tilt {
                if let Some(fm) = api.gui_set_m4x4 {
                    let _ = fm(tx, sp, &IDENTITY_16);
                    done |= 1;
                }
            }
            if reset_warp {
                if let Some(fw) = api.gui_set_warp {
                    let w = WarpEffect::default();
                    let _ = fw(tx, sp, &w);
                    done |= 2;
                }
            }
        });
    }
    done
}

fn with_pooled_tx<F: FnOnce(&NativeGuiApi, *mut c_void)>(f: F) -> i32 {
    let api = init_native_gui_api();
    if (api.caps & CAP_TX_POOL) == 0 {
        return 0;
    }
    let (Some(f_create), Some(f_apply)) = (api.tx_create, api.tx_apply) else {
        return 0;
    };
    let Ok(mut guard) = POOLED_TX.lock() else {
        return 0;
    };
    if *guard == 0 {
        let created = unsafe { f_create() };
        if created.is_null() {
            return 0;
        }
        *guard = created as usize;
    }
    let tx = *guard as *mut c_void;
    f(api, tx);
    unsafe {
        f_apply(tx);
    }
    1
}

static IDENTITY_16: [f32; 16] = [
    1.0, 0.0, 0.0, 0.0,
    0.0, 1.0, 0.0, 0.0,
    0.0, 0.0, 1.0, 0.0,
    0.0, 0.0, 0.0, 1.0,
];

pub fn commit_reset_surface(sc_ptr: i64, reset_tilt: bool, reset_warp: bool) -> i32 {
    if sc_ptr == 0 {
        return 0;
    }
    with_pooled_tx(|api, tx| unsafe {
        let _ = with_acquired_sc(api, sc_ptr, |sp| {
            if reset_tilt {
                if let Some(fm) = api.gui_set_m4x4 {
                    let _ = fm(tx, sp, &IDENTITY_16);
                }
            }
            if reset_warp {
                if let Some(fw) = api.gui_set_warp {
                    let w = WarpEffect::default();
                    let _ = fw(tx, sp, &w);
                }
            }
        });
    })
}

pub fn commit_thumb_handoff(thumb_ptr: i64, parent_ptr: i64, screen_w: i32, screen_h: i32) -> i32 {
    if thumb_ptr == 0 {
        return 0;
    }
    with_pooled_tx(|api, tx| unsafe {
        let (Some(acq), Some(rel)) = (api.sc_acquire, api.sc_release) else { return; };
        let thumb_raw = thumb_ptr as usize as *mut c_void;
        acq(thumb_raw);
        let thumb_sp = &thumb_raw as *const *mut c_void;

        if parent_ptr != 0 {
            let parent_raw = parent_ptr as usize as *mut c_void;
            acq(parent_raw);
            let parent_sp = &parent_raw as *const *mut c_void;
            if let Some(f_rep) = api.gui_reparent {
                let _ = f_rep(tx, thumb_sp, parent_sp);
            }
            if let Some(f_lay) = api.gui_set_layer {
                let _ = f_lay(tx, thumb_sp, i32::MAX);
            }
            rel(parent_raw);
        }

        if let Some(f_mat) = api.gui_set_matrix {
            let _ = f_mat(tx, thumb_sp, 1.0, 0.0, 0.0, 1.0);
        }
        if let Some(fm) = api.gui_set_m4x4 {
            let _ = fm(tx, thumb_sp, &IDENTITY_16);
        }
        if let Some(fw) = api.gui_set_warp {
            let w = WarpEffect::default();
            let _ = fw(tx, sp_ref(thumb_sp), &w);
        }
        if let Some(f_pos) = api.gui_set_pos {
            let _ = f_pos(tx, thumb_sp, 0.0, 0.0);
        }
        if let Some(f_crop) = api.gui_set_crop {
            let rect = GuiRect {
                left: 0,
                top: 0,
                right: screen_w.max(1),
                bottom: screen_h.max(1),
            };
            let _ = f_crop(tx, thumb_sp, &rect);
        }
        if let Some(f_cr) = api.gui_set_corner {
            let _ = f_cr(tx, thumb_sp, 0.0);
        }
        if let Some(f_al) = api.gui_set_alpha {
            let _ = f_al(tx, thumb_sp, 1.0);
        }
        if let Some(f_sh) = api.gui_show {
            let _ = f_sh(tx, thumb_sp);
        } else if let Some(f_v) = api.tx_set_vis {
            f_v(tx, thumb_raw, 1);
        }
        rel(thumb_raw);
    })
}

#[inline(always)]
fn sp_ref(p: *const *mut c_void) -> *const *mut c_void {
    p
}

pub fn commit_thumb_alpha(thumb_ptr: i64, alpha: f32, hide_and_detach: bool) -> i32 {
    if thumb_ptr == 0 {
        return 0;
    }
    with_pooled_tx(|api, tx| unsafe {
        let _ = with_acquired_sc(api, thumb_ptr, |sp| {
            if let Some(f_al) = api.gui_set_alpha {
                let _ = f_al(tx, sp, alpha);
            }
            if hide_and_detach {
                if let Some(f_hd) = api.gui_hide {
                    let _ = f_hd(tx, sp);
                } else if let Some(f_v) = api.tx_set_vis {
                    f_v(tx, *sp, 0);
                }
                if let Some(f_rep) = api.gui_reparent {
                    let null_parent: *mut c_void = std::ptr::null_mut();
                    let _ = f_rep(tx, sp, &null_parent as *const *mut c_void);
                }
            }
        });
    })
}

pub fn commit_reparent(sc_ptr: i64, parent_ptr: i64) -> i32 {
    if sc_ptr == 0 {
        return 0;
    }
    with_pooled_tx(|api, tx| unsafe {
        let (Some(acq), Some(rel), Some(f_rep)) =
            (api.sc_acquire, api.sc_release, api.gui_reparent) else { return; };
        let sc_raw = sc_ptr as usize as *mut c_void;
        acq(sc_raw);
        let sc_sp = &sc_raw as *const *mut c_void;
        if parent_ptr != 0 {
            let parent_raw = parent_ptr as usize as *mut c_void;
            acq(parent_raw);
            let parent_sp = &parent_raw as *const *mut c_void;
            let _ = f_rep(tx, sc_sp, parent_sp);
            rel(parent_raw);
        } else {
            let null_parent: *mut c_void = std::ptr::null_mut();
            let _ = f_rep(tx, sc_sp, &null_parent as *const *mut c_void);
        }
        rel(sc_raw);
    })
}

pub const PILL_FLAG_MATRIX: i32 = 1 << 0;
pub const PILL_FLAG_POS: i32 = 1 << 1;
pub const PILL_FLAG_RESET_WARP: i32 = 1 << 2;
pub const PILL_FLAG_RESET_M16: i32 = 1 << 3;
pub const PILL_FLAG_ALPHA: i32 = 1 << 4;
pub const PILL_FLAG_LAYER: i32 = 1 << 5;
pub const PILL_FLAG_SHOW: i32 = 1 << 6;
pub const PILL_FLAG_HIDE: i32 = 1 << 7;

#[allow(clippy::too_many_arguments)]
pub fn commit_pill_tx(
    tx_ptr: i64,
    sc_ptr: i64,
    flags: i32,
    layer_order: i32,
    m00: f32,
    m10: f32,
    m01: f32,
    m11: f32,
    pos_x: f32,
    pos_y: f32,
    alpha: f32,
    corner: f32,
) -> i32 {
    if tx_ptr == 0 || sc_ptr == 0 || flags == 0 {
        return 0;
    }
    let api = init_native_gui_api();
    let tx = tx_ptr as usize as *mut c_void;
    let mut applied = 0i32;
    unsafe {
        let _ = with_acquired_sc(api, sc_ptr, |sp| {
            if (flags & PILL_FLAG_LAYER) != 0 {
                let mut ok = false;
                if let Some(f_lay) = api.gui_set_layer {
                    let _ = f_lay(tx, sp, layer_order);
                    ok = true;
                }
                if let Some(f_cr) = api.gui_set_corner {
                    let _ = f_cr(tx, sp, corner);
                    ok = true;
                }
                if ok {
                    applied |= PILL_FLAG_LAYER;
                }
            }
            if (flags & PILL_FLAG_MATRIX) != 0 {
                if let Some(f_mat) = api.gui_set_matrix {
                    let _ = f_mat(tx, sp, m00, m10, m01, m11);
                    applied |= PILL_FLAG_MATRIX;
                }
            }
            if (flags & PILL_FLAG_POS) != 0 {
                if let Some(f_pos) = api.gui_set_pos {
                    let _ = f_pos(tx, sp, pos_x, pos_y);
                    applied |= PILL_FLAG_POS;
                }
            }
            if (flags & PILL_FLAG_RESET_WARP) != 0 {
                if let Some(fw) = api.gui_set_warp {
                    let w = WarpEffect::default();
                    let _ = fw(tx, sp, &w);
                    applied |= PILL_FLAG_RESET_WARP;
                }
            }
            if (flags & PILL_FLAG_RESET_M16) != 0 {
                if let Some(fm) = api.gui_set_m4x4 {
                    let _ = fm(tx, sp, &IDENTITY_16);
                    applied |= PILL_FLAG_RESET_M16;
                }
            }
            if (flags & PILL_FLAG_ALPHA) != 0 {
                if let Some(f_al) = api.gui_set_alpha {
                    let _ = f_al(tx, sp, alpha);
                    applied |= PILL_FLAG_ALPHA;
                }
            }
            if (flags & PILL_FLAG_SHOW) != 0 {
                if let Some(f_sh) = api.gui_show {
                    let _ = f_sh(tx, sp);
                    applied |= PILL_FLAG_SHOW;
                }
            } else if (flags & PILL_FLAG_HIDE) != 0 {
                if let Some(f_hd) = api.gui_hide {
                    let _ = f_hd(tx, sp);
                    applied |= PILL_FLAG_HIDE;
                }
            }
        });
    }
    applied
}

// ============================================================================
// 96-Slot SurfaceFxSlab & 64-Slot SpringClockSlab
// ============================================================================

const FX_SLOTS: usize = 96;
const STALE_PTR_TIMEOUT_NS: u64 = 2_000_000_000;
const WIN_MATCH_MAX_AGE_NS: u64 = 250_000_000;

#[derive(Copy, Clone)]
pub struct FxSlot {
    pub sc_ptr: u64,
    pub last_ts_ns: u64,
    pub kind: u8,
    pub is_open: bool,
    pub has_m16: bool,
    pub has_warp: bool,
    pub m16: [f32; 16],
    pub warp24: [f32; 24],
    pub seq: u32,
    pub center_x: f32,
    pub center_y: f32,
    pub win_fade_start_ns: u64,
    pub win_visible_start_ns: u64,
    pub win_opaque_ns: u64,
    pub win_close_alpha: f32,
    pub last_open_sx: f32,
    pub last_norm_span: f32,
    pub growing_open: bool,
    pub tilted: bool,
    pub warped: bool,
}

impl FxSlot {
    const fn empty() -> Self {
        Self {
            sc_ptr: 0,
            last_ts_ns: 0,
            kind: 0,
            is_open: true,
            has_m16: false,
            has_warp: false,
            m16: [0.0; 16],
            warp24: [0.0; 24],
            seq: 0,
            center_x: 0.0,
            center_y: 0.0,
            win_fade_start_ns: 0,
            win_visible_start_ns: 0,
            win_opaque_ns: 0,
            win_close_alpha: 1.0,
            last_open_sx: 0.0,
            last_norm_span: -1.0,
            growing_open: true,
            tilted: false,
            warped: false,
        }
    }

    fn reset_keep_key(&mut self, sc_ptr: u64, now_ns: u64) {
        *self = Self::empty();
        self.sc_ptr = sc_ptr;
        self.last_ts_ns = now_ns;
    }
}

#[derive(Copy, Clone, Default)]
pub struct IconSyncMatch {
    pub growing_open: bool,
    pub win_fade_start_ns: u64,
    pub win_visible_start_ns: u64,
    pub win_opaque_ns: u64,
    pub win_close_alpha: f32,
    pub last_open_sx: f32,
}

pub struct SurfaceFxSlab {
    slots: [FxSlot; FX_SLOTS],
}

impl SurfaceFxSlab {
    pub const fn new() -> Self {
        Self {
            slots: [FxSlot::empty(); FX_SLOTS],
        }
    }

    fn get_or_alloc_idx(&mut self, sc_ptr: u64, now_ns: u64) -> usize {
        let mut free_idx: Option<usize> = None;
        let mut oldest_idx = 0usize;
        let mut oldest_ts = u64::MAX;

        for (i, s) in self.slots.iter().enumerate() {
            if s.sc_ptr == sc_ptr {
                return i;
            }
            if s.sc_ptr == 0 && free_idx.is_none() {
                free_idx = Some(i);
            }
            if s.last_ts_ns < oldest_ts {
                oldest_ts = s.last_ts_ns;
                oldest_idx = i;
            }
        }
        let target = free_idx.unwrap_or(oldest_idx);
        self.slots[target].reset_keep_key(sc_ptr, now_ns);
        target
    }

    fn check_stale(&mut self, idx: usize, now_ns: u64) {
        let s = &mut self.slots[idx];
        if s.last_ts_ns > 0 && now_ns > s.last_ts_ns && (now_ns - s.last_ts_ns) > STALE_PTR_TIMEOUT_NS {
            let key = s.sc_ptr;
            s.reset_keep_key(key, now_ns);
        }
    }

    pub fn record_fx(
        &mut self,
        sc_ptr: u64,
        now_ns: u64,
        has_m16: bool,
        m16: &[f32; 16],
        has_warp: bool,
        warp24: &[f32; 24],
        kind: u8,
        cx: f32,
        cy: f32,
        is_open: bool,
    ) {
        if sc_ptr == 0 {
            return;
        }
        let idx = self.get_or_alloc_idx(sc_ptr, now_ns);
        self.check_stale(idx, now_ns);
        let s = &mut self.slots[idx];
        s.last_ts_ns = now_ns;
        s.kind = kind;
        s.is_open = is_open;
        s.center_x = cx;
        s.center_y = cy;
        s.has_m16 = has_m16;
        if has_m16 {
            s.m16.copy_from_slice(m16);
            s.tilted = true;
        }
        s.has_warp = has_warp;
        if has_warp {
            s.warp24.copy_from_slice(warp24);
            s.warped = true;
        }
        s.seq = s.seq.wrapping_add(1).max(1);
    }

    pub fn record_win_fade(
        &mut self,
        win_sc_ptr: u64,
        cx: f32,
        cy: f32,
        is_open: bool,
        fade_start_ns: u64,
        vis_start_ns: u64,
        opaque_ns: u64,
        close_alpha: f32,
        open_sx: f32,
        now_ns: u64,
    ) {
        if win_sc_ptr == 0 {
            return;
        }
        let idx = self.get_or_alloc_idx(win_sc_ptr, now_ns);
        self.check_stale(idx, now_ns);
        let s = &mut self.slots[idx];
        s.last_ts_ns = now_ns;
        s.kind = KIND_WIN;
        s.is_open = is_open;
        s.center_x = cx;
        s.center_y = cy;
        s.win_fade_start_ns = fade_start_ns;
        s.win_visible_start_ns = vis_start_ns;
        s.win_opaque_ns = opaque_ns;
        s.win_close_alpha = close_alpha;
        s.last_open_sx = open_sx;
    }

    pub fn query_icon_sync(
        &mut self,
        icon_sc_ptr: u64,
        icon_cx: f32,
        icon_cy: f32,
        norm_span: f32,
        is_open: bool,
        now_ns: u64,
    ) -> IconSyncMatch {
        let mut out = IconSyncMatch {
            growing_open: is_open,
            win_close_alpha: 1.0,
            ..Default::default()
        };

        if icon_sc_ptr != 0 {
            let idx = self.get_or_alloc_idx(icon_sc_ptr, now_ns);
            self.check_stale(idx, now_ns);
            let s = &mut self.slots[idx];
            s.kind = KIND_ICON;
            s.is_open = is_open;
            if s.last_norm_span < 0.0 {
                s.growing_open = is_open;
            } else if norm_span > s.last_norm_span + 0.002 {
                s.growing_open = true;
            } else if norm_span < s.last_norm_span - 0.002 {
                s.growing_open = false;
            }
            s.last_norm_span = norm_span;
            s.last_ts_ns = now_ns;
            out.growing_open = s.growing_open;
        }

        // Spatial-temporal nearest match among active KIND_WIN slots using resolved direction
        let eff_open = out.growing_open;
        let mut best_dist = f32::MAX;
        let mut best_ts = 0u64;
        let mut best_idx: Option<usize> = None;
        let have_coords = icon_cx > 0.5 || icon_cy > 0.5;

        for (i, w) in self.slots.iter().enumerate() {
            if w.sc_ptr == 0 || w.kind != KIND_WIN || w.is_open != eff_open {
                continue;
            }
            if now_ns < w.last_ts_ns || (now_ns - w.last_ts_ns) > WIN_MATCH_MAX_AGE_NS {
                continue;
            }
            if have_coords && (w.center_x > 0.5 || w.center_y > 0.5) {
                let dx = icon_cx - w.center_x;
                let dy = icon_cy - w.center_y;
                let d2 = dx * dx + dy * dy;
                if d2 < best_dist - 1.0 || ((d2 - best_dist).abs() <= 1.0 && w.last_ts_ns > best_ts) {
                    best_dist = d2;
                    best_ts = w.last_ts_ns;
                    best_idx = Some(i);
                }
            } else if best_idx.is_none() && w.last_ts_ns > best_ts {
                best_ts = w.last_ts_ns;
                best_idx = Some(i);
            }
        }

        if let Some(wi) = best_idx {
            let w = &self.slots[wi];
            out.win_fade_start_ns = w.win_fade_start_ns;
            out.win_visible_start_ns = w.win_visible_start_ns;
            out.win_opaque_ns = w.win_opaque_ns;
            out.win_close_alpha = w.win_close_alpha;
            out.last_open_sx = w.last_open_sx;
        }
        out
    }

    pub fn read_fx_into(&mut self, sc_ptr: u64, now_ns: u64, out42: &mut [f32; 42]) -> i32 {
        out42.fill(0.0);
        if sc_ptr == 0 {
            return 0;
        }
        for i in 0..self.slots.len() {
            if self.slots[i].sc_ptr == sc_ptr {
                self.check_stale(i, now_ns);
                let s = &self.slots[i];
                let mut flags = 0i32;
                if s.has_m16 {
                    flags |= 1;
                    out42[1..17].copy_from_slice(&s.m16);
                }
                if s.has_warp {
                    flags |= 2;
                    out42[17..41].copy_from_slice(&s.warp24);
                }
                out42[0] = flags as f32;
                out42[41] = s.seq as f32;
                return flags;
            }
        }
        0
    }

    pub fn clear_slot(&mut self, sc_ptr: u64) {
        if sc_ptr == 0 {
            return;
        }
        for s in self.slots.iter_mut() {
            if s.sc_ptr == sc_ptr {
                *s = FxSlot::empty();
            }
        }
    }
}

#[repr(C)]
struct LibcTimespec {
    tv_sec: i64,
    tv_nsec: i64,
}

extern "C" {
    fn clock_gettime(clk_id: i32, tp: *mut LibcTimespec) -> i32;
}

#[inline(always)]
fn monotonic_now_ns() -> u64 {
    let mut ts = LibcTimespec { tv_sec: 0, tv_nsec: 0 };
    unsafe {
        if clock_gettime(1, &mut ts as *mut LibcTimespec) == 0 && ts.tv_sec >= 0 && ts.tv_nsec >= 0 {
            (ts.tv_sec as u64)
                .saturating_mul(1_000_000_000)
                .saturating_add(ts.tv_nsec as u64)
        } else {
            0
        }
    }
}

static SURFACE_FX_SLAB: Mutex<SurfaceFxSlab> = Mutex::new(SurfaceFxSlab::new());

const CLOCK_SLOTS: usize = 64;

#[derive(Copy, Clone)]
struct ClockSlot {
    anim_id: i32,
    used: bool,
    last_real_ms: i64,
    virtual_ms: i64,
    frac_rem: f64,
    touch_seq: u64,
}

impl ClockSlot {
    const fn empty() -> Self {
        Self {
            anim_id: 0,
            used: false,
            last_real_ms: 0,
            virtual_ms: 0,
            frac_rem: 0.0,
            touch_seq: 0,
        }
    }
}

pub struct SpringClockSlab {
    slots: [ClockSlot; CLOCK_SLOTS],
    seq: u64,
}

impl SpringClockSlab {
    pub const fn new() -> Self {
        Self {
            slots: [ClockSlot::empty(); CLOCK_SLOTS],
            seq: 0,
        }
    }

    pub fn step(&mut self, anim_id: i32, real_ms: i64, anim_rate: f32) -> i64 {
        if real_ms == 0 {
            return real_ms;
        }
        let is_unity = (anim_rate - 1.0).abs() < 0.01;
        let rate = if is_unity { 1.0f64 } else { anim_rate.clamp(0.10, 4.0) as f64 };
        self.seq = self.seq.wrapping_add(1);
        let mut free_idx: Option<usize> = None;
        let mut oldest_idx = 0usize;
        let mut oldest_seq = u64::MAX;

        for (i, s) in self.slots.iter().enumerate() {
            if s.used && s.anim_id == anim_id {
                let slot = &mut self.slots[i];
                slot.touch_seq = self.seq;
                let dt = real_ms - slot.last_real_ms;
                if slot.last_real_ms == 0 || dt <= 0 || dt >= 2500 {
                    if is_unity {
                        slot.used = false;
                        return real_ms;
                    }
                    slot.last_real_ms = real_ms;
                    slot.virtual_ms = real_ms;
                    slot.frac_rem = 0.0;
                    return slot.virtual_ms;
                }
                let dt_clamped = dt.min(48) as f64;
                let scaled = dt_clamped * rate + slot.frac_rem;
                let adv = (scaled.floor() as i64).max(1);
                slot.frac_rem = (scaled - (adv as f64)).max(0.0);
                slot.last_real_ms = real_ms;
                slot.virtual_ms += adv;
                return slot.virtual_ms;
            }
            if !s.used && free_idx.is_none() {
                free_idx = Some(i);
            }
            if s.touch_seq < oldest_seq {
                oldest_seq = s.touch_seq;
                oldest_idx = i;
            }
        }
        if is_unity {
            return real_ms;
        }
        let target = free_idx.unwrap_or(oldest_idx);
        self.slots[target] = ClockSlot {
            anim_id,
            used: true,
            last_real_ms: real_ms,
            virtual_ms: real_ms,
            frac_rem: 0.0,
            touch_seq: self.seq,
        };
        real_ms
    }
}

static SPRING_CLOCK_SLAB: Mutex<SpringClockSlab> = Mutex::new(SpringClockSlab::new());

#[inline(always)]
unsafe fn jni_set_long_array(
    env: *mut c_void,
    arr: *mut c_void,
    start: i32,
    len: i32,
    ptr: *const i64,
) {
    type SetLongArrayRegion =
        unsafe extern "C" fn(*mut c_void, *mut c_void, i32, i32, *const i64);
    let vtable = *(env as *const *const *const c_void);
    let f: SetLongArrayRegion = std::mem::transmute(*vtable.add(212));
    f(env, arr, start, len, ptr);
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeInitDirectGui(
    _env: *mut c_void,
    _cls: *mut c_void,
) -> i32 {
    init_native_gui_api().caps
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeComputeAndApplyDirect(
    _env: *mut c_void,
    _cls: *mut c_void,
    tx_ptr: i64,
    sc_ptr: i64,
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
    kind: i32,
    now_ns: i64,
    win_alpha: f32,
) -> i32 {
    if tx_ptr == 0 || sc_ptr == 0 || screen_w <= 1.0 || screen_h <= 1.0 {
        return 0;
    }
    let api = init_native_gui_api();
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

    let mut res = 0i32;
    let mut m16 = IDENTITY_16;
    let tilt_nontrivial = want_m16 != 0 && (out26[0].abs() >= 0.05 || out26[1].abs() >= 0.05);
    let mut did_m16 = false;
    if tilt_nontrivial {
        build_local_row_major_tilt_4x4(
            piv_x,
            piv_y,
            extent_w,
            extent_h,
            out26[0],
            out26[1],
            inv_d,
            &mut m16,
        );
        if (k_scale - 1.0).abs() > 0.002 {
            let k = k_scale;
            let inv_k = 1.0 / k;
            let m0 = m16[0];
            let m1 = m16[1] * k;
            let m4 = m16[4] * inv_k;
            let m5 = m16[5];
            let m8 = m16[8];
            let m9 = m16[9] * k;
            let m12 = m16[12];
            let m13 = m16[13] * k;
            m16[0] = m0;
            m16[1] = m1;
            m16[3] = piv_x - piv_x * m0 - conj_piv_y * m1;
            m16[4] = m4;
            m16[5] = m5;
            m16[6] = m16[6] * inv_k;
            m16[7] = conj_piv_y - piv_x * m4 - conj_piv_y * m5;
            m16[8] = m8;
            m16[9] = m9;
            m16[11] = -piv_x * m8 - conj_piv_y * m9;
            m16[12] = m12;
            m16[13] = m13;
            m16[15] = 1.0 - piv_x * m12 - conj_piv_y * m13;
        }
        did_m16 = true;
    }

    let mut warp24 = IDENTITY_WARP_24;
    let mut did_warp = false;
    if want_warp != 0 {
        let mut candidate = [0.0f32; 24];
        candidate.copy_from_slice(&out26[2..26]);
        if warp_is_nontrivial(&candidate) {
            warp24 = candidate;
            did_warp = true;
        }
    }

    let tx = tx_ptr as usize as *mut c_void;
    unsafe {
        let mut applied_any = false;
        let _ = with_acquired_sc(api, sc_ptr, |sp| {
            if did_m16 {
                if let Some(fm) = api.gui_set_m4x4 {
                    let _ = fm(tx, sp, &m16);
                    res |= RES_TILTED;
                    applied_any = true;
                }
            } else if want_m16 != 0 {
                if let Some(fm) = api.gui_set_m4x4 {
                    let _ = fm(tx, sp, &IDENTITY_16);
                }
            }
            if did_warp {
                if let Some(fw) = api.gui_set_warp {
                    let w = WarpEffect {
                        enable: 1,
                        _pad: [0; 3],
                        points: warp24,
                    };
                    let _ = fw(tx, sp, &w);
                    res |= RES_WARPED;
                    applied_any = true;
                }
            } else if want_warp != 0 {
                if let Some(fw) = api.gui_set_warp {
                    let w = WarpEffect::default();
                    let _ = fw(tx, sp, &w);
                }
            }
            if win_alpha >= 0.0 && win_alpha <= 1.0 {
                if let Some(fa) = api.gui_set_alpha {
                    let _ = fa(tx, sp, win_alpha);
                    applied_any = true;
                }
            }
        });
        if applied_any {
            res |= RES_DIRECT_USED;
        }
    }

    if let Ok(mut slab) = SURFACE_FX_SLAB.lock() {
        let k = if kind == KIND_ICON as i32 { KIND_ICON } else { KIND_WIN };
        slab.record_fx(
            sc_ptr as u64,
            now_ns.max(0) as u64,
            did_m16,
            &m16,
            did_warp,
            &warp24,
            k,
            card_cx,
            card_cy,
            is_open != 0,
        );
    }

    res
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeApplyDirectAlpha(
    _env: *mut c_void,
    _cls: *mut c_void,
    tx_ptr: i64,
    sc_ptr: i64,
    alpha: f32,
) -> i32 {
    direct_apply_alpha(tx_ptr, sc_ptr, alpha)
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeApplyDirectCorner(
    _env: *mut c_void,
    _cls: *mut c_void,
    tx_ptr: i64,
    sc_ptr: i64,
    r: f32,
    w: f32,
    ver: i32,
    use_ext: i32,
) -> i32 {
    direct_apply_corner(tx_ptr, sc_ptr, r, w, ver, use_ext != 0)
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeApplyDirectMatrixPos(
    _env: *mut c_void,
    _cls: *mut c_void,
    tx_ptr: i64,
    sc_ptr: i64,
    dsdx: f32,
    dtdx: f32,
    dtdy: f32,
    dsdy: f32,
    px: f32,
    py: f32,
) -> i32 {
    direct_apply_matrix_pos(tx_ptr, sc_ptr, dsdx, dtdx, dtdy, dsdy, px, py)
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeApplyDirectCrop(
    _env: *mut c_void,
    _cls: *mut c_void,
    tx_ptr: i64,
    sc_ptr: i64,
    l: i32,
    t: i32,
    r: i32,
    b: i32,
) -> i32 {
    direct_apply_crop(tx_ptr, sc_ptr, l, t, r, b)
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeApplyDirectReset(
    _env: *mut c_void,
    _cls: *mut c_void,
    tx_ptr: i64,
    sc_ptr: i64,
    reset_tilt: i32,
    reset_warp: i32,
) -> i32 {
    direct_apply_reset(tx_ptr, sc_ptr, reset_tilt != 0, reset_warp != 0)
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeRecordWinFade(
    _env: *mut c_void,
    _cls: *mut c_void,
    win_sc_ptr: i64,
    cx: f32,
    cy: f32,
    is_open: i32,
    fade_start_ns: i64,
    vis_start_ns: i64,
    opaque_ns: i64,
    close_alpha: f32,
    open_sx: f32,
    now_ns: i64,
) {
    if win_sc_ptr == 0 {
        return;
    }
    if let Ok(mut slab) = SURFACE_FX_SLAB.lock() {
        slab.record_win_fade(
            win_sc_ptr as u64,
            cx,
            cy,
            is_open != 0,
            fade_start_ns.max(0) as u64,
            vis_start_ns.max(0) as u64,
            opaque_ns.max(0) as u64,
            close_alpha,
            open_sx,
            now_ns.max(0) as u64,
        );
    }
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeQueryIconSync(
    env: *mut c_void,
    _cls: *mut c_void,
    icon_sc_ptr: i64,
    icon_cx: f32,
    icon_cy: f32,
    norm_span: f32,
    is_open: i32,
    now_ns: i64,
    out_longs4: *mut c_void,
    out_floats4: *mut c_void,
) -> i32 {
    let m = if let Ok(mut slab) = SURFACE_FX_SLAB.lock() {
        slab.query_icon_sync(
            icon_sc_ptr.max(0) as u64,
            icon_cx,
            icon_cy,
            norm_span,
            is_open != 0,
            now_ns.max(0) as u64,
        )
    } else {
        IconSyncMatch::default()
    };
    unsafe {
        if !out_longs4.is_null() {
            let ls = [
                m.win_fade_start_ns as i64,
                m.win_visible_start_ns as i64,
                m.win_opaque_ns as i64,
                if m.growing_open { 1 } else { 0 },
            ];
            jni_set_long_array(env, out_longs4, 0, 4, ls.as_ptr());
        }
        if !out_floats4.is_null() {
            let fs = [m.win_close_alpha, m.last_open_sx, 0.0, 0.0];
            jni_set_float_array(env, out_floats4, 0, 4, fs.as_ptr());
        }
    }
    if m.growing_open { 1 } else { 0 }
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeReadSurfaceFx(
    env: *mut c_void,
    _cls: *mut c_void,
    sc_ptr: i64,
    out42_arr: *mut c_void,
) -> i32 {
    if out42_arr.is_null() {
        return 0;
    }
    let mut out42 = [0.0f32; 42];
    let flags = if sc_ptr == 0 {
        0
    } else if let Ok(mut slab) = SURFACE_FX_SLAB.lock() {
        slab.read_fx_into(sc_ptr as u64, monotonic_now_ns(), &mut out42)
    } else {
        0
    };
    unsafe {
        jni_set_float_array(env, out42_arr, 0, 42, out42.as_ptr());
    }
    flags
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeClearSurfaceSlot(
    _env: *mut c_void,
    _cls: *mut c_void,
    sc_ptr: i64,
) {
    if sc_ptr == 0 {
        return;
    }
    if let Ok(mut slab) = SURFACE_FX_SLAB.lock() {
        slab.clear_slot(sc_ptr as u64);
    }
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeStepSpringClock(
    _env: *mut c_void,
    _cls: *mut c_void,
    anim_id: i32,
    real_ms: i64,
    anim_rate: f32,
) -> i64 {
    if real_ms == 0 {
        return real_ms;
    }
    if let Ok(mut slab) = SPRING_CLOCK_SLAB.lock() {
        slab.step(anim_id, real_ms, anim_rate)
    } else {
        real_ms
    }
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeCommitResetSurface(
    _env: *mut c_void,
    _cls: *mut c_void,
    sc_ptr: i64,
    reset_tilt: i32,
    reset_warp: i32,
) -> i32 {
    commit_reset_surface(sc_ptr, reset_tilt != 0, reset_warp != 0)
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeCommitThumbHandoff(
    _env: *mut c_void,
    _cls: *mut c_void,
    thumb_ptr: i64,
    parent_ptr: i64,
    screen_w: i32,
    screen_h: i32,
) -> i32 {
    commit_thumb_handoff(thumb_ptr, parent_ptr, screen_w, screen_h)
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeCommitThumbAlpha(
    _env: *mut c_void,
    _cls: *mut c_void,
    thumb_ptr: i64,
    alpha: f32,
    hide_and_detach: i32,
) -> i32 {
    commit_thumb_alpha(thumb_ptr, alpha, hide_and_detach != 0)
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeCommitReparent(
    _env: *mut c_void,
    _cls: *mut c_void,
    sc_ptr: i64,
    parent_ptr: i64,
) -> i32 {
    commit_reparent(sc_ptr, parent_ptr)
}

#[no_mangle]
pub extern "C" fn Java_me_rk_foldmotion_FoldMath_nativeCommitPillTx(
    _env: *mut c_void,
    _cls: *mut c_void,
    tx_ptr: i64,
    sc_ptr: i64,
    flags: i32,
    layer_order: i32,
    m00: f32,
    m10: f32,
    m01: f32,
    m11: f32,
    pos_x: f32,
    pos_y: f32,
    alpha: f32,
    corner: f32,
) -> i32 {
    commit_pill_tx(
        tx_ptr, sc_ptr, flags, layer_order,
        m00, m10, m01, m11, pos_x, pos_y, alpha, corner,
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_warp_effect_abi_layout() {
        assert_eq!(std::mem::size_of::<WarpEffect>(), 100);
        let w = WarpEffect::default();
        let base = &w as *const WarpEffect as usize;
        let p_enable = &w.enable as *const u8 as usize;
        let p_points = &w.points as *const [f32; 24] as usize;
        assert_eq!(p_enable - base, 0);
        assert_eq!(p_points - base, 4);
        assert_eq!(std::mem::size_of::<GuiRect>(), 16);
    }

    #[test]
    fn test_surface_fx_slab_96_slots_and_lru() {
        let mut slab = SurfaceFxSlab::new();
        for i in 1u64..=100 {
            let mut m = [0.0f32; 16];
            m[0] = i as f32;
            let mut warp = [0.0f32; 24];
            warp[0] = -(i as f32);
            slab.record_fx(i * 0x100, i * 1_000_000, true, &m, true, &warp, KIND_WIN, 540.0, 1200.0, true);
        }
        // First 4 evicted by LRU; 5..=100 preserved (96 slots)
        let mut out42 = [0.0f32; 42];
        let now_ns = 100_000_000u64;
        assert_eq!(slab.read_fx_into(1 * 0x100, now_ns, &mut out42), 0);
        assert_eq!(slab.read_fx_into(4 * 0x100, now_ns, &mut out42), 0);
        for i in 5u64..=100 {
            let flags = slab.read_fx_into(i * 0x100, now_ns, &mut out42);
            assert_eq!(flags, 3);
            assert_eq!(out42[0], 3.0);
            assert_eq!(out42[1], i as f32);
            assert_eq!(out42[17], -(i as f32));
            assert!(out42[41] >= 1.0);
        }
    }

    #[test]
    fn test_slab_resets_stale_reused_pointer() {
        let mut slab = SurfaceFxSlab::new();
        let sc = 0xDEAD_BEEFu64;
        let t0 = 1_000_000_000u64;
        slab.record_win_fade(sc, 300.0, 600.0, true, 123, 456, 789, 0.5, 0.8, t0);
        let mut m = [0.0f32; 16];
        m[0] = 2.0;
        let warp = [0.25f32; 24];
        slab.record_fx(sc, t0, true, &m, true, &warp, KIND_WIN, 300.0, 600.0, true);

        let mut out42 = [0.0f32; 42];
        // Fresh read within 2s succeeds
        assert_eq!(slab.read_fx_into(sc, t0 + 100_000_000, &mut out42), 3);

        // Reuse > 2s later auto-clears stale fields on SAME pointer sc
        assert_eq!(slab.read_fx_into(sc, t0 + 2_500_000_000, &mut out42), 0);
        let matched = slab.query_icon_sync(sc, 305.0, 605.0, 0.4, true, t0 + 2_600_000_000);
        assert_eq!(matched.win_fade_start_ns, 0);

        // And explicit clear removes active FX slot immediately
        slab.record_fx(sc, t0 + 2_700_000_000, true, &m, true, &warp, KIND_WIN, 300.0, 600.0, true);
        assert_eq!(slab.read_fx_into(sc, t0 + 2_710_000_000, &mut out42), 3);
        slab.clear_slot(sc);
        assert_eq!(slab.read_fx_into(sc, t0 + 2_720_000_000, &mut out42), 0);
    }

    #[test]
    fn test_spatial_temporal_win_icon_match() {
        let mut slab = SurfaceFxSlab::new();
        let now = 5_000_000_000u64;
        slab.record_win_fade(0x1001, 200.0, 400.0, true, 111, 112, 113, 1.0, 0.2, now - 20_000_000);
        slab.record_win_fade(0x1002, 540.0, 1200.0, true, 222, 223, 224, 1.0, 0.4, now - 10_000_000);
        slab.record_win_fade(0x1003, 880.0, 2000.0, false, 333, 334, 335, 0.3, 0.9, now - 5_000_000);
        // Stale window (>250ms) at same coords should be ignored
        slab.record_win_fade(0x1004, 200.0, 400.0, true, 999, 999, 999, 1.0, 0.1, now - 300_000_000);

        let q1 = slab.query_icon_sync(0x2001, 210.0, 410.0, 0.25, true, now);
        let q2 = slab.query_icon_sync(0x2002, 535.0, 1190.0, 0.30, true, now);
        let q3 = slab.query_icon_sync(0x2003, 885.0, 2005.0, 0.80, false, now);
        assert_eq!(q1.win_fade_start_ns, 111);
        assert_eq!(q2.win_fade_start_ns, 222);
        assert_eq!(q3.win_fade_start_ns, 333);

        // Concurrent opposite directions on two icons never ping-pong growing_open
        let qa = slab.query_icon_sync(0x2001, 210.0, 410.0, 0.35, true, now + 16_000_000);
        let qb = slab.query_icon_sync(0x2003, 885.0, 2005.0, 0.70, false, now + 16_000_000);
        assert!(qa.growing_open);
        assert!(!qb.growing_open);
    }

    #[test]
    fn test_spring_clock_slab_64_slots() {
        let mut clocks = SpringClockSlab::new();
        assert_eq!(clocks.step(1, 0, 0.25), 0);
        assert_eq!(clocks.step(1, 1000, 1.0), 1000);
        // 0.25x scaling across 64 concurrent animators without LRU eviction
        for id in 10..74 {
            assert_eq!(clocks.step(id, 1000, 0.25), 1000);
            assert_eq!(clocks.step(id, 1002, 0.25), 1001); // max(1, floor(0.5)) = 1ms
        }
        // Re-stepping earliest id (10) continues from 1001 rather than resetting to 1012
        assert_eq!(clocks.step(10, 1010, 0.25), 1003);
        // >= 2500ms idle gap resets virtual clock to real_ms even on reused hash id
        assert_eq!(clocks.step(73, 4000, 0.25), 4000);
    }

    #[test]
    fn test_direct_entrypoints_reject_null_ptrs() {
        assert_eq!(direct_apply_alpha(0, 0x1000, 1.0), 0);
        assert_eq!(direct_apply_alpha(0x1000, 0, 1.0), 0);
        assert_eq!(direct_apply_corner(0, 0x1000, 10.0, 1.0, 0, false), 0);
        assert_eq!(direct_apply_corner(0x1000, 0, 10.0, 1.0, 0, false), 0);
        assert_eq!(direct_apply_matrix_pos(0, 0x1000, 1.0, 0.0, 0.0, 1.0, 0.0, 0.0), 0);
        assert_eq!(direct_apply_matrix_pos(0x1000, 0, 1.0, 0.0, 0.0, 1.0, 0.0, 0.0), 0);
        assert_eq!(direct_apply_crop(0, 0x1000, 0, 0, 100, 100), 0);
        assert_eq!(direct_apply_crop(0x1000, 0, 0, 0, 100, 100), 0);
        assert_eq!(commit_thumb_handoff(0, 0x2000, 1080, 2408), 0);
        assert_eq!(commit_thumb_alpha(0, 0.5, false), 0);
        assert_eq!(commit_reset_surface(0, true, true), 0);
        assert_eq!(commit_reparent(0, 0x2000), 0);
        assert_eq!(commit_pill_tx(0, 0x1000, 1, 0, 1.0, 0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 0.0), 0);
        assert_eq!(commit_pill_tx(0x1000, 0, 1, 0, 1.0, 0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 0.0), 0);
    }

    #[test]
    fn test_query_icon_sync_single_call_direction_flip() {
        let mut slab = SurfaceFxSlab::new();
        let now = 8_000_000_000u64;
        slab.record_win_fade(0x3001, 400.0, 800.0, true, 555, 556, 557, 1.0, 0.3, now - 10_000_000);
        // Seed icon growing upward -> growing_open=true
        let _ = slab.query_icon_sync(0x4001, 405.0, 805.0, 0.20, true, now);
        // Caller passes is_open=false, Rust sees growth 0.20 -> 0.35 and flips growing_open=true:
        // must match the KIND_WIN slot with is_open=true in a SINGLE call without a 2nd query!
        let m = slab.query_icon_sync(0x4001, 405.0, 805.0, 0.35, false, now + 16_000_000);
        assert!(m.growing_open);
        assert_eq!(m.win_fade_start_ns, 555);
    }

    #[test]
    fn test_warp_is_nontrivial_threshold() {
        let mut w = IDENTITY_WARP_24;
        assert!(!warp_is_nontrivial(&w));
        w[0] += 0.002;
        assert!(!warp_is_nontrivial(&w));
        w[0] = IDENTITY_WARP_24[0] + 0.01;
        assert!(warp_is_nontrivial(&w));
    }
}


