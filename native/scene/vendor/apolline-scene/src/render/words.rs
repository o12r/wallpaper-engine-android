//! Text layers' words drawn anew when scripts change them, into the same texture and the same
//! effect targets, at the new words' size.

use std::sync::Arc;

use super::{Base, Drawn, reserve, upload::fill};
use crate::tex::Texture;
use crate::text::Lettering;

pub(super) struct Words {
    pub lettering: Arc<Lettering>,
    /// The words tried last, which aren't tried again until they change.
    pub shown: Option<String>,
    /// The words in the texture now; none while they're the ones the layer was prepared with.
    pub drawn: Option<String>,
    /// The picture of the words the layer was prepared with.
    pub prepared: Arc<Texture>,
    /// The texture they're drawn into, which the layer's own step reads.
    pub texture: glow::Texture,
    /// What the texture takes, counted in the renderer's budget.
    pub bytes: usize,
}

/// What a picture of words takes: its texture with its mipmaps.
pub(super) fn bytes(texture: &Texture) -> usize {
    texture.images[0].iter().map(|mip| mip.pixels.len()).sum()
}

impl Drawn {
    /// Draws new words in place of the old and places the layer by their size, within the
    /// renderer's budget, which `allocated` is all of its layers' share of.
    ///
    /// # Safety
    /// The GL context must be current on this thread.
    pub(super) unsafe fn retext(&mut self, gl: &glow::Context, text: &str, allocated: &mut usize) {
        let Some(words) = self.words.as_mut() else {
            return;
        };
        if words.shown.as_deref() == Some(text) {
            return;
        }
        // Words that don't fit or that GL won't take leave the layer as it was, and aren't
        // tried again until they change.
        words.shown = Some(text.to_owned());
        let lettering = Arc::clone(&words.lettering);
        unsafe { self.redraw(gl, text, lettering, allocated) };
    }

    /// WE-ANDROID: draws the layer's words again in another font or on another background
    /// colour, as a script now has them. A font it hasn't kept, or one it already has, leaves
    /// the layer as it was.
    ///
    /// # Safety
    /// The GL context must be current on this thread.
    pub(super) unsafe fn restyle(
        &mut self,
        gl: &glow::Context,
        style: &crate::script::Style,
        allocated: &mut usize,
    ) {
        let Some(words) = self.words.as_mut() else {
            return;
        };
        let next = match style {
            crate::script::Style::Font(name) => words.lettering.in_font(name),
            crate::script::Style::Ground(colour) => words.lettering.on_background(*colour),
        };
        let Some(next) = next else {
            return;
        };
        let text = words
            .shown
            .clone()
            .unwrap_or_else(|| words.lettering.words.clone());
        unsafe { self.redraw(gl, &text, Arc::new(next), allocated) };
    }

    /// Draws `text` as `lettering` has it, which the layer keeps once it is drawn.
    unsafe fn redraw(
        &mut self,
        gl: &glow::Context,
        text: &str,
        lettering: Arc<Lettering>,
        allocated: &mut usize,
    ) {
        let Some(words) = self.words.as_mut() else {
            return;
        };
        let raster = lettering.raster(text);
        let (width, height) = (raster.texture.width, raster.texture.height);
        let (was, will) = self.chain.as_ref().map_or((0, 0), |chain| {
            (chain.bytes(chain.size()), chain.bytes((width, height)))
        });
        let bytes = bytes(&raster.texture);
        let mut total = allocated.saturating_sub(words.bytes + was);
        if reserve(&mut total, bytes + will).is_err() {
            return;
        }
        if unsafe { fill(gl, words.texture, &raster.texture) }.is_err() {
            // GL may have taken some of its levels; the old words go back in whole.
            // WE-ANDROID: as it was lettered, which is not the lettering tried.
            let old = match &words.drawn {
                Some(drawn) => &words.lettering.raster(drawn).texture,
                None => &*words.prepared,
            };
            let _ = unsafe { fill(gl, words.texture, old) };
            return;
        }
        *allocated = total;
        words.bytes = bytes;
        words.lettering = lettering;
        words.drawn = Some(text.to_owned());
        let whole = [width as f32, height as f32, width as f32, height as f32];
        let own = match self.chain.as_mut() {
            Some(chain) => {
                unsafe { chain.resize(gl, (width, height)) };
                self.step.inputs[0].resolution = whole;
                chain.own()
            }
            None => &mut self.step,
        };
        own.inputs[0].resolution = whole;
        own.uv_max = [1.0; 2];
        if let Base::Picture { size, anchor, .. } = &mut self.base {
            *size = raster.size;
            *anchor = raster.anchor;
        }
        let pose = self.posed;
        self.pose(&pose);
    }
}
