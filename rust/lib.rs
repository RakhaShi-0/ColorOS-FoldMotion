#![allow(non_snake_case)]
use std::os::raw::c_void;

#[inline]
fn eval_bell(p: f32, is_open: bool, open_end_p: f32, uncurl_speed: f32) -> f32 {
    let pc = p.clamp(0.0, 1.0);
    let spd = uncurl_speed.clamp(0.15, 2.50);
    if is_open {
        // OPEN:
        // - Immediate smooth C1 lift-off from icon origin (peak at u=0.30) so 1.00x morphs right away
        // - Smooth cosine uncurl into open_end_p
        let end_p = open_end_p.clamp(0.75, 0.99);
        let u = (pc / end_p).clamp(0.0, 1.0);
        if u <= 0.0 || u >= 1.0 {
            0.0
        } else {
            let peak = 0.30;
            if u < peak {
                let k = u / peak;
                (0.5 * (1.0 - (k * std::f32::consts::PI).cos())).powf(1.05)
            } else {
                let k = (u - peak) / (1.0 - peak);
                (0.5 * (1.0 + (k * std::f32::consts::PI).cos())).powf(0.85 * spd)
            }
        }
    } else {
        // CLOSE / BACK-TO-HOME:
        // - Smooth C1 entry from p=0.985
        // - Gentle C1 landing tail down to p=0.006 (powf 1.30 * spd)
        let u = ((pc - 0.006) / 0.979).clamp(0.0, 1.0);
        if u <= 0.0 || u >= 1.0 {
            0.0
        } else {
            let peak = 0.38;
            if u < peak {
                let k = u / peak;
                0.5 * (1.0 - (k * std::f32::consts::PI).cos())
            } else {
                let k = (u - peak) / (1.0 - peak);
                (0.5 * (1.0 + (k * std::f32::consts::PI).cos())).powf(1.30 * spd)
            }
        }
    }
}

#[inline]
fn warp_corner(cx: f32, cy: f32, ix: f32, iy: f32, w: f32, clean_funnel: bool) -> (f32, f32) {
    let opp_x = 0.5 * (1.0 - cx * ix);
    let near_x = 1.0 - opp_x;
    let iy_eff = signed_pow(iy, 0.65);
    let near_y = 0.5 * (1.0 + cy * iy_eff);
    let far_y = 1.0 - near_y;

    let (dx_in, dy_in) = if clean_funnel {
        // Stronger inward pinch on both lower corners so edges funnel cleanly with zero outward horns
        (
            (0.56 * opp_x * near_y + 0.28 * near_x * near_y + 0.02 * opp_x * far_y) * w,
            (0.32 * opp_x * near_y + 0.20 * near_x * near_y) * w,
        )
    } else {
        (
            (0.48 * opp_x * near_y + 0.16 * near_x * near_y + 0.03 * opp_x * far_y) * w,
            (0.29 * opp_x * near_y + 0.13 * near_x * near_y) * w,
        )
    };

    (
        (cx - cx * dx_in).clamp(-1.0, 1.0),
        (cy - cy * dy_in).clamp(-1.0, 1.0),
    )
}

#[inline]
fn lerp(a: f32, b: f32, t: f32) -> f32 {
    a + (b - a) * t
}

#[inline]
fn signed_pow(v: f32, exp: f32) -> f32 {
    if v == 0.0 {
        0.0
    } else {
        v.signum() * v.abs().powf(exp)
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
    let wt = (bell * tilt_scale).clamp(0.0, 1.85);
    let nx = (((card_cx / screen_w) - 0.5) * 2.0).clamp(-1.0, 1.0);
    let ny = (((card_cy / screen_h) - 0.5) * 2.0).clamp(-1.0, 1.0);

    let rot_x = -signed_pow(ny, 0.45) * 25.5 * wt;
    let rot_y = -signed_pow(nx, 0.50) * 15.5 * wt;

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
) -> (i32, [f32; 26], f32) {
    let mut out = [0.0f32; 26];
    let bell = eval_bell(p, is_open, open_end_p, uncurl_speed);
    let env_w = (bell * weight).clamp(0.0, 1.5);
    let nx = (((card_cx / screen_w) - 0.5) * 2.0).clamp(-1.0, 1.0);
    let ny = (((card_cy / screen_h) - 0.5) * 2.0).clamp(-1.0, 1.0);
    let r_edge = ((nx * nx + ny * ny) * 0.5).sqrt().clamp(0.0, 1.0);
    let edge_gain = 0.72 + 0.60 * r_edge.powf(0.85);
    let w_tilt = (env_w * tilt_scale).clamp(0.0, 1.85);
    let w_warp = (env_w * warp_scale * edge_gain).clamp(0.0, 2.75);

    if w_tilt < 0.004 && w_warp < 0.004 {
        out[2..26].copy_from_slice(&IDENTITY_WARP_24);
        return (0, out, 0.0);
    }

    let ix = nx;
    let iy = -ny;
    let iy_eff = signed_pow(iy, 0.65);

    out[0] = -signed_pow(ny, 0.45) * 25.5 * w_tilt;
    out[1] = -signed_pow(nx, 0.50) * 15.5 * w_tilt;

    let (tlx, tly) = warp_corner(-1.0, 1.0, ix, iy, w_warp, clean);
    let (trx, try_) = warp_corner(1.0, 1.0, ix, iy, w_warp, clean);
    let (brx, bry) = warp_corner(1.0, -1.0, ix, iy, w_warp, clean);
    let (blx, bly) = warp_corner(-1.0, -1.0, ix, iy, w_warp, clean);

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

    if clean {
        let top_arch = -0.032 * near_top * w_warp;
        let bot_arch = 0.024 * near_bot * w_warp;

        out[10] = lerp(tlx, trx, 1.0 / 3.0).clamp(-1.0, 1.0);
        out[11] = (lerp(tly, try_, 1.0 / 3.0) + top_arch * (0.4 + 0.6 * (0.5 + 0.5 * ix))).clamp(-1.0, 1.0);
        out[12] = lerp(tlx, trx, 2.0 / 3.0).clamp(-1.0, 1.0);
        out[13] = (lerp(tly, try_, 2.0 / 3.0) + top_arch * (0.4 + 0.6 * (0.5 - 0.5 * ix))).clamp(-1.0, 1.0);

        let far_right = 0.5 * (1.0 - ix);
        let bell_r = far_right * 0.045 * w_warp;
        out[14] = (lerp(trx, brx, 1.0 / 3.0) + bell_r * near_bot).clamp(-1.0, 1.0);
        out[15] = lerp(try_, bry, 1.0 / 3.0).clamp(-1.0, 1.0);
        out[16] = (lerp(trx, brx, 2.0 / 3.0) + bell_r * near_top * 0.4).clamp(-1.0, 1.0);
        out[17] = lerp(try_, bry, 2.0 / 3.0).clamp(-1.0, 1.0);

        out[18] = lerp(brx, blx, 1.0 / 3.0).clamp(-1.0, 1.0);
        out[19] = (lerp(bry, bly, 1.0 / 3.0) + bot_arch * (0.4 + 0.6 * (0.5 - 0.5 * ix))).clamp(-1.0, 1.0);
        out[20] = lerp(brx, blx, 2.0 / 3.0).clamp(-1.0, 1.0);
        out[21] = (lerp(bry, bly, 2.0 / 3.0) + bot_arch * (0.4 + 0.6 * (0.5 + 0.5 * ix))).clamp(-1.0, 1.0);

        let far_left = 0.5 * (1.0 + ix);
        let bell_l = far_left * 0.045 * w_warp;
        out[22] = (lerp(blx, tlx, 1.0 / 3.0) - bell_l * near_top * 0.4).clamp(-1.0, 1.0);
        out[23] = lerp(bly, tly, 1.0 / 3.0).clamp(-1.0, 1.0);
        out[24] = (lerp(blx, tlx, 2.0 / 3.0) - bell_l * near_bot).clamp(-1.0, 1.0);
        out[25] = lerp(bly, tly, 2.0 / 3.0).clamp(-1.0, 1.0);
    } else {
        let top_fold = -0.105 * near_top * w_warp;
        let bot_fold = 0.105 * near_bot * w_warp;

        out[10] = lerp(tlx, trx, 1.0 / 3.0).clamp(-1.0, 1.0);
        out[11] = (lerp(tly, try_, 1.0 / 3.0) + top_fold * (0.35 + 0.65 * (0.5 + 0.5 * ix))).clamp(-1.0, 1.0);
        out[12] = lerp(tlx, trx, 2.0 / 3.0).clamp(-1.0, 1.0);
        out[13] = (lerp(tly, try_, 2.0 / 3.0) + top_fold * (0.35 + 0.65 * (0.5 - 0.5 * ix))).clamp(-1.0, 1.0);

        let far_right = 0.5 * (1.0 - ix);
        let off_c_x = (-far_right * 0.19 * near_top + far_right * 0.025 * (1.0 - near_top)) * w_warp;
        let off_d_x = (-far_right * 0.19 * near_bot + far_right * 0.025 * (1.0 - near_bot)) * w_warp;
        let fold_shift_y = (-0.105 * near_top + 0.105 * near_bot) * w_warp;

        out[14] = (lerp(trx, brx, 1.0 / 3.0) + off_c_x).clamp(-1.0, 1.0);
        out[15] = (lerp(try_, bry, 1.0 / 3.0) + fold_shift_y * (0.45 + 0.55 * near_top)).clamp(-1.0, 1.0);
        out[16] = (lerp(trx, brx, 2.0 / 3.0) + off_d_x).clamp(-1.0, 1.0);
        out[17] = (lerp(try_, bry, 2.0 / 3.0) + fold_shift_y * (0.45 + 0.55 * near_bot)).clamp(-1.0, 1.0);

        out[18] = lerp(brx, blx, 1.0 / 3.0).clamp(-1.0, 1.0);
        out[19] = (lerp(bry, bly, 1.0 / 3.0) + bot_fold * (0.35 + 0.65 * (0.5 - 0.5 * ix))).clamp(-1.0, 1.0);
        out[20] = lerp(brx, blx, 2.0 / 3.0).clamp(-1.0, 1.0);
        out[21] = (lerp(bry, bly, 2.0 / 3.0) + bot_fold * (0.35 + 0.65 * (0.5 + 0.5 * ix))).clamp(-1.0, 1.0);

        let far_left = 0.5 * (1.0 + ix);
        let off_g_x = (far_left * 0.19 * near_bot - far_left * 0.025 * (1.0 - near_bot)) * w_warp;
        let off_h_x = (far_left * 0.19 * near_top - far_left * 0.025 * (1.0 - near_top)) * w_warp;

        out[22] = (lerp(blx, tlx, 1.0 / 3.0) + off_g_x).clamp(-1.0, 1.0);
        out[23] = (lerp(bly, tly, 1.0 / 3.0) + fold_shift_y * (0.45 + 0.55 * near_bot)).clamp(-1.0, 1.0);
        out[24] = (lerp(blx, tlx, 2.0 / 3.0) + off_h_x).clamp(-1.0, 1.0);
        out[25] = (lerp(bly, tly, 2.0 / 3.0) + fold_shift_y * (0.45 + 0.55 * near_top)).clamp(-1.0, 1.0);
    }

    (1, out, env_w)
}

#[inline]
fn build_local_row_major_tilt_4x4(
    px: f32,
    py: f32,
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

    let m00 = r00 + px * inv_d * r20;
    let m01 = r01 + px * inv_d * r21;
    let m02 = r02 + px * inv_d * r22;
    m[0] = m00;
    m[1] = m01;
    m[2] = m02;
    m[3] = px - px * m00 - py * m01;

    let m10 = r10 + py * inv_d * r20;
    let m11 = r11 + py * inv_d * r21;
    let m12 = r12 + py * inv_d * r22;
    m[4] = m10;
    m[5] = m11;
    m[6] = m12;
    m[7] = py - px * m10 - py * m11;

    m[8] = r20;
    m[9] = r21;
    m[10] = r22;
    m[11] = -px * r20 - py * r21;

    let m30 = inv_d * r20;
    let m31 = inv_d * r21;
    let m32 = inv_d * r22;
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
    let (active, out, _) = compute_warp_tilt_inner(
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
    compute_m16: i32,
    out43_arr: *mut c_void,
) -> i32 {
    if screen_w <= 1.0 || screen_h <= 1.0 || out43_arr.is_null() {
        return 0;
    }
    let (active, out26, env_w) = compute_warp_tilt_inner(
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
    );

    let mut out43 = [0.0f32; 43];
    out43[0..26].copy_from_slice(&out26);
    if active != 0 && compute_m16 != 0 {
        build_local_row_major_tilt_4x4(
            piv_x,
            piv_y,
            out26[0],
            out26[1],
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
) -> i32 {
    if width <= 0 || full_h <= width {
        return full_h;
    }
    if p <= 0.14 {
        return width;
    }
    if p >= 0.62 {
        return full_h;
    }
    let mut t = (p - 0.14) / 0.48;
    t = t * t * (3.0 - 2.0 * t);
    let ease = t * (0.35 + 0.65 * t);
    (width as f32 + (full_h - width) as f32 * ease).round() as i32
}
