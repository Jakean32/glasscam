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

fn text(ui: &mut Ui, area: Rect, label: &str, size: f32, color: Color) {
    let l = ui.layout_text(label, &TextStyle::new(size).weight(Weight::Medium));
    ui.painter().text_centered(area, &l, color, 1.0);
}

/// A round button filling `d` points.
fn round(ui: &mut Ui, d: f32, fill: Color, label: &str) -> bool {
    let r = ui.allocate_response(vec2(d, d), Sense::Click);
    let shrink = if r.held { 4.0 } else { 0.0 };
    ui.painter().fill(r.rect.shrink(shrink), Corner::Circular((d - 2.0 * shrink) / 2.0), fill);
    text(ui, r.rect, label, 17.0, Color::WHITE);
    r.clicked
}

struct GlassCam {
    exposure: f32,
    zoom: f32,
    image: Option<(ImageId, f32)>,
}

impl App for GlassCam {
    fn setup(&mut self, ctx: &mut Context) {
        ctx.quality = Quality::Low;
        ctx.theme.glass_style = GlassStyle::LITE;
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
        let at = |x: f32, y: f32, pw: f32, ph: f32| Rect::from_center_size(vec2(x, y), vec2(pw, ph));
        let glass = |id: &'static str, area: Rect, pad: f32| {
            let radius = (area.max.x - area.min.x).min(area.max.y - area.min.y) / 2.0;
            Panel::new(id, area).corner(Corner::Radius(radius)).padding(pad)
        };

        glass("exposure", at(c.x, screen.min.y + 66.0, 340.0, 56.0), 14.0).show(ctx, |ui| {
            ui.slider(&mut self.exposure, 0.0..=1.0);
        });

        // Zoom ring: drag sideways, the scale turns like a wheel.
        let ring = at(c.x, screen.min.y + h - 90.0, 420.0, 130.0);
        glass("zoom", ring, 0.0).show(ctx, |ui| {
            let r = ui.allocate_response(vec2(420.0, 130.0), Sense::Drag);
            if r.held {
                self.zoom = (self.zoom - r.delta.x / 420.0).clamp(0.0, 1.0);
            }
            let mid = r.rect.center().x;
            let top = r.rect.min.y;
            for i in 0..=30 {
                let a = (i as f32 / 30.0 - self.zoom) * 1.8;
                if a.abs() > 0.75 {
                    continue;
                }
                let p = vec2(mid + 240.0 * a.sin(), top + 20.0 + 240.0 * (1.0 - a.cos()));
                let (tw, th) = if i % 10 == 0 { (4.0, 18.0) } else { (2.0, 10.0) };
                ui.painter().fill(Rect::from_center_size(p, vec2(tw, th)), Corner::Circular(tw / 2.0), Color::WHITE);
            }
            ui.painter().fill(at(mid, top + 40.0, 4.0, 12.0), Corner::Circular(2.0), Color::ORANGE);
            let pill = at(mid, top + 88.0, 76.0, 40.0);
            ui.painter().fill(pill, Corner::Circular(20.0), Color::black(0.55));
            let label = format!("{:.1}×", 1.0 + 3.0 * self.zoom);
            text(ui, pill, &label, 18.0, Color::ORANGE);
        });

        let x = screen.min.x + w - 80.0;
        glass("flip", at(x, c.y - 140.0, 68.0, 68.0), 0.0).show(ctx, |ui| {
            if round(ui, 68.0, Color::black(0.35), "Flip") {
                COMMAND.store(2, SeqCst);
            }
        });
        region(ctx, "ring", at(x, c.y, 92.0, 92.0), |ui| {
            let r = ui.allocate_response(vec2(92.0, 92.0), Sense::Click);
            ui.painter().fill(r.rect, Corner::Circular(46.0), Color::WHITE);
            ui.painter().fill(r.rect.shrink(5.0), Corner::Circular(41.0), Color::black(0.8));
            let inner = r.rect.shrink(if r.held { 14.0 } else { 9.0 });
            ui.painter().fill(inner, Corner::Circular(46.0), Color::WHITE);
            if r.clicked {
                COMMAND.store(1, SeqCst);
            }
        });
        region(ctx, "mode", at(x, c.y + 78.0, 100.0, 30.0), |ui| {
            let area = at(x, c.y + 78.0, 100.0, 30.0);
            text(ui, area, "PHOTO", 15.0, Color::ORANGE);
        });
        glass("log", at(x, c.y + 150.0, 60.0, 60.0), 0.0).show(ctx, |ui| {
            if round(ui, 60.0, Color::black(0.35), "Log") {
                COMMAND.store(3, SeqCst);
            }
        });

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
