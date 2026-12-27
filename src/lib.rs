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

    fn update(&mut self, ctx: &mut Context, info: &FrameInfo) {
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

        let pill = |id: &'static str, x: f32, y: f32, pw: f32, ph: f32| {
            Panel::new(id, Rect::from_center_size(vec2(x, y), vec2(pw, ph)))
                .corner(Corner::Radius(pw.min(ph) / 2.0))
                .padding(20.0)
        };
        let stats = format!("frame {:.0} ms", info.interval_ms);
        pill("stats", c.x, screen.min.y + 70.0, 260.0, 72.0).show(ctx, |ui| {
            ui.heading(&stats);
        });
        pill("exposure", c.x - 250.0, screen.min.y + h - 80.0, 440.0, 72.0).show(ctx, |ui| {
            ui.slider(&mut self.exposure, 0.0..=1.0);
        });
        pill("zoom", c.x + 220.0, screen.min.y + h - 80.0, 440.0, 72.0).show(ctx, |ui| {
            ui.slider(&mut self.zoom, 0.0..=1.0);
        });
        EXPOSURE.store((self.exposure * 100.0) as i32, SeqCst);
        ZOOM.store((self.zoom * 100.0) as i32, SeqCst);

        let x = screen.min.x + w - 90.0;
        for (id, label, cmd, dy) in [("flip", "Flip", 2, -140.0), ("shutter", "Photo", 1, 0.0), ("log", "Log", 3, 140.0)] {
            pill(id, x, c.y + dy, 120.0, 100.0).show(ctx, |ui| {
                if ui.prominent_button(label).clicked() {
                    COMMAND.store(cmd, SeqCst);
                }
            });
        }
    }
}

#[unsafe(no_mangle)]
fn android_main(app: rust_glass::android_activity::AndroidApp) {
    let cam = GlassCam { exposure: 0.5, zoom: 0.0, image: None };
    if let Err(e) = rust_glass::run(app, Options::default(), cam) {
        log::error!("{e}");
    }
}
