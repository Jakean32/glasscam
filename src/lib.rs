#![cfg(target_os = "android")]
use rust_glass::prelude::*;

struct GlassCam {
    exposure: f32,
}

impl App for GlassCam {
    fn update(&mut self, ctx: &mut Context, _: &FrameInfo) {
        let screen = ctx.screen;
        // Placeholder until the camera texture lands.
        ctx.background().gradient(screen.expand(64.0), 0.0, Color::INDIGO, Color::ORANGE, vec2(0.5, 0.5));
        let panel = Rect::from_center_size(screen.center(), vec2(360.0, 220.0));
        Panel::new("main", panel).padding(22.0).show(ctx, |ui| {
            ui.heading("GlassCam test (no camera yet)");
            ui.slider(&mut self.exposure, 0.0..=1.0);
        });
    }
}

#[unsafe(no_mangle)]
fn android_main(app: rust_glass::android_activity::AndroidApp) {
    if let Err(e) = rust_glass::run(app, Options::default(), GlassCam { exposure: 0.5 }) {
        log::error!("{e}");
    }
}
