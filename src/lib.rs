#![cfg(target_os = "android")]
use jni::{JNIEnv, objects::{JByteArray, JClass}, sys::jint};
use rust_glass::prelude::*;
use std::sync::{Mutex, atomic::{AtomicI32, Ordering::SeqCst}};

static FRAME: Mutex<Option<(Vec<u8>, u32, u32)>> = Mutex::new(None);
static COMMAND: AtomicI32 = AtomicI32::new(0);
static EXPOSURE: AtomicI32 = AtomicI32::new(50);
static ZOOM: AtomicI32 = AtomicI32::new(0);

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_glasscam_CameraActivity_nativeFrame(env: JNIEnv, _: JClass, data: JByteArray, w: jint, h: jint) -> jint {
    if let Ok(v) = env.convert_byte_array(&data) {
        *FRAME.lock().unwrap() = Some((v, w as u32, h as u32));
    }
    COMMAND.swap(0, SeqCst) | (EXPOSURE.load(SeqCst) << 4) | (ZOOM.load(SeqCst) << 11)
}

fn at(x: f32, y: f32, w: f32, h: f32) -> Rect {
    Rect::from_center_size(vec2(x, y), vec2(w, h))
}

fn text(ui: &mut Ui, area: Rect, label: &str, size: f32, color: Color) {
    let l = ui.layout_text(label, &TextStyle::new(size).weight(Weight::Medium));
    ui.painter().text_centered(area, &l, color, 1.0);
}

/// A capsule or circle of clear glass.
fn glass(ctx: &mut Context, id: &str, area: Rect, f: impl FnOnce(&mut Ui)) {
    let radius = (area.max.x - area.min.x).min(area.max.y - area.min.y) / 2.0;
    let clear = ctx.theme.clear;
    Panel::new(id, area).corner(Corner::Radius(radius)).material(clear).padding(0.0).show(ctx, f);
}

fn glass_button(ctx: &mut Context, id: &str, area: Rect, label: &str, color: Color) -> bool {
    let mut clicked = false;
    glass(ctx, id, area, |ui| {
        let r = ui.allocate_response(vec2(area.max.x - area.min.x, area.max.y - area.min.y), Sense::Click);
        text(ui, r.rect, label, if r.held { 14.0 } else { 16.0 }, color);
        clicked = r.clicked;
    });
    clicked
}

struct GlassCam {
    exposure: f32,
    zoom: f32,
    image: Option<(ImageId, f32)>,
}

impl App for GlassCam {
    fn setup(&mut self, ctx: &mut Context) {
        ctx.quality = Quality::Auto;
        ctx.theme.dark = true;
        ctx.theme.glass_tint = 0.0;
        ctx.theme.accent = Color::ORANGE;
    }

    fn update(&mut self, ctx: &mut Context, _: &FrameInfo) {
        let new = FRAME.lock().unwrap().take();
        if let Some((rgba, w, h)) = new {
            let id = match self.image {
                Some((id, _)) => {
                    ctx.update_image(id, w, h, rgba);
                    id
                }
                None => ctx.add_dynamic_image(w, h, rgba),
            };
            self.image = Some((id, w as f32 / h as f32));
        }
        ctx.request_repaint();

        let screen = ctx.screen;
        let c = screen.center();
        let (w, h) = (screen.max.x - screen.min.x, screen.max.y - screen.min.y);
        if let Some((id, aspect)) = self.image {
            let size = if w / h > aspect { vec2(w, w / aspect) } else { vec2(h * aspect, h) };
            ctx.background().image(Rect::from_center_size(c, size), 0.0, id, rect(0.0, 0.0, 1.0, 1.0), Color::WHITE);
        }
        let bottom = screen.min.y + h;

        glass(ctx, "exposure", at(c.x, screen.min.y + 62.0, 300.0, 48.0), |ui| {
            let r = ui.allocate_response(vec2(300.0, 48.0), Sense::Drag);
            if r.held {
                self.exposure = (self.exposure + r.delta.x / 260.0).clamp(0.0, 1.0);
            }
            let y = r.rect.center().y;
            let x = r.rect.min.x + 20.0 + 260.0 * self.exposure;
            ui.painter().fill(at(r.rect.center().x, y, 260.0, 3.0), Corner::Circular(1.5), Color::black(0.3));
            ui.painter().fill(at(x, y, 20.0, 20.0), Corner::Circular(10.0), Color::ORANGE);
        });

        glass(ctx, "ring", at(c.x, bottom - 138.0, 400.0, 70.0), |ui| {
            let r = ui.allocate_response(vec2(400.0, 70.0), Sense::Drag);
            if r.held {
                self.zoom = (self.zoom - r.delta.x / 400.0).clamp(0.0, 1.0);
            }
            let (mid, top) = (r.rect.center().x, r.rect.min.y);
            for i in 0..=30 {
                let a = (i as f32 / 30.0 - self.zoom) * 1.8;
                if a.abs() > 0.7 {
                    continue;
                }
                let p = vec2(mid + 250.0 * a.sin(), top + 18.0 + 120.0 * (1.0 - a.cos()));
                let (tw, th) = if i % 10 == 0 { (3.0, 16.0) } else { (2.0, 9.0) };
                ui.painter().fill(at(p.x, p.y, tw, th), Corner::Circular(1.0), Color::WHITE);
            }
            ui.painter().fill(at(mid, top + 36.0, 3.0, 8.0), Corner::Circular(1.5), Color::ORANGE);
            let label = format!("{:.1}×", 1.0 + 3.0 * self.zoom);
            text(ui, at(mid, top + 54.0, 80.0, 20.0), &label, 15.0, Color::ORANGE);
        });
        for (id, label, z, dx) in [("z1", "1×", 0.0, -64.0), ("z2", "2×", 1.0 / 3.0, 0.0), ("z4", "4×", 1.0, 64.0)] {
            let color = if (self.zoom - z).abs() < 0.02 { Color::ORANGE } else { Color::WHITE };
            if glass_button(ctx, id, at(c.x + dx, bottom - 60.0, 52.0, 52.0), label, color) {
                self.zoom = z;
            }
        }

        let x = screen.min.x + w - 80.0;
        if glass_button(ctx, "flip", at(x, c.y - 140.0, 64.0, 64.0), "Flip", Color::WHITE) {
            COMMAND.store(2, SeqCst);
        }
        glass(ctx, "shutter", at(x, c.y, 96.0, 96.0), |ui| {
            let r = ui.allocate_response(vec2(96.0, 96.0), Sense::Click);
            let d = if r.held { 64.0 } else { 74.0 };
            ui.painter().fill(at(r.rect.center().x, r.rect.center().y, d, d), Corner::Circular(d / 2.0), Color::WHITE);
            if r.clicked {
                COMMAND.store(1, SeqCst);
            }
        });
        glass_button(ctx, "mode", at(x, c.y + 80.0, 92.0, 34.0), "PHOTO", Color::ORANGE);
        if glass_button(ctx, "log", at(x, c.y + 150.0, 56.0, 56.0), "Log", Color::WHITE) {
            COMMAND.store(3, SeqCst);
        }

        EXPOSURE.store((self.exposure * 100.0) as i32, SeqCst);
        ZOOM.store((self.zoom * 100.0) as i32, SeqCst);
    }
}

#[unsafe(no_mangle)]
fn android_main(app: rust_glass::android_activity::AndroidApp) {
    let cam = GlassCam { exposure: 0.5, zoom: 0.0, image: None };
    if let Err(e) = rust_glass::run(app, Options::default(), cam) {
        log::error!("{e}");
    }
}
