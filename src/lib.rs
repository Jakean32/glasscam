#![cfg(target_os = "android")]
use rust_glass::prelude::*;

struct GlassCam {
    exposure: f32,
}

impl App for GlassCam {
    fn setup(&mut self, ctx: &mut Context) {
        // Cheaper glass for the Adreno 610.
        ctx.quality = Quality::Low;
        ctx.theme.glass_style = GlassStyle::LITE;
    }

    fn update(&mut self, ctx: &mut Context, info: &FrameInfo) {
        let screen = ctx.screen;
        let c = screen.center();
        let (w, h) = (screen.max.x - screen.min.x, screen.max.y - screen.min.y);
        ctx.background().gradient(screen.expand(64.0), 0.0, Color::INDIGO, Color::ORANGE, vec2(0.5, 0.5));

        let pill = |id: &'static str, x: f32, y: f32, pw: f32, ph: f32| {
            Panel::new(id, Rect::from_center_size(vec2(x, y), vec2(pw, ph)))
                .corner(Corner::Radius(pw.min(ph) / 2.0))
                .padding(20.0)
        };

        let gpu = info.gpu.gpu_ms.unwrap_or(0.0);
        let stats = format!("frame {:.0} ms  gpu {:.0} ms", info.interval_ms, gpu);
        pill("stats", c.x, screen.min.y + 70.0, 360.0, 72.0).show(ctx, |ui| {
            ui.heading(&stats);
        });
        pill("exposure", c.x, screen.min.y + h - 80.0, 460.0, 72.0).show(ctx, |ui| {
            ui.slider(&mut self.exposure, 0.0..=1.0);
        });
        // Right rail with the round shutter (no function until the camera is in).
        let x = screen.min.x + w - 80.0;
        pill("rail", x, c.y, 120.0, 340.0).show(ctx, |_| {});
        pill("shutter", x, c.y, 88.0, 88.0).show(ctx, |_| {});
    }
}

#[unsafe(no_mangle)]
fn android_main(app: rust_glass::android_activity::AndroidApp) {
    if let Err(e) = rust_glass::run(app, Options::default(), GlassCam { exposure: 0.5 }) {
        log::error!("{e}");
    }
}
