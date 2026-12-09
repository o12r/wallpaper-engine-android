//! Text layers: their fonts read once per preparation, their words drawn as they first stand,
//! and the lettering kept for the renderer to draw new words when scripts change them.

use std::collections::HashMap;
use std::sync::Arc;

use ab_glyph::FontArc;

use super::{Blending, Layer, Project, diagnostic, material::Resources};
use crate::Error;
use crate::scene::{Image, Text};
use crate::text::{self, Lettering};

/// Wallpaper Engine's own font, for what a layer's font has no glyphs for.
const STOCK: &str = "fonts/NotoSans-Regular.ttf";

/// WE-ANDROID: the most fonts a text layer's script may switch between.
const MOST_FONTS: usize = 48;

pub(super) type Fonts = HashMap<String, Result<FontArc, String>>;

impl Project {
    pub(super) fn text_layer(
        &self,
        words: &Text,
        fonts: &mut Fonts,
        resources: &mut Resources,
        remaining: &mut usize,
        still: bool,
    ) -> Result<Layer, Error> {
        // WE-ANDROID: a font the project doesn't ship (Wallpaper Engine falls back to its own) draws in
        // the stock font instead of dropping the layer.
        let font = match self.font(&words.font, fonts, remaining) {
            Ok(font) => font,
            Err(_) if words.font != STOCK => self.font(STOCK, fonts, remaining)?,
            Err(error) => return Err(error),
        };
        let others: Vec<FontArc> = (words.font != STOCK)
            .then(|| self.font(STOCK, fonts, remaining).ok())
            .flatten()
            .into_iter()
            .collect();
        let (effects, undrawn) = self.effects(&words.layer, resources, remaining, still)?;
        let mut lettering = Lettering::new(font, others, words, !effects.is_empty());
        // WE-ANDROID: the fonts a script on the layer's font may switch to: those the scene's
        // properties name or offer, read once and shared with the layers that name them.
        if words.font_scripted {
            let mut faces: HashMap<String, FontArc> = HashMap::new();
            for name in self.font_names().into_iter().take(MOST_FONTS) {
                if let Ok(face) = self.font(&name, fonts, remaining) {
                    faces.insert(name, face);
                }
            }
            if let Some(own) = fonts.get(&words.font).and_then(|font| font.clone().ok()) {
                faces.insert(words.font.clone(), own);
            }
            lettering = lettering.with_faces(faces);
        }
        let raster = lettering.raster(&words.text);
        let bytes: usize = raster.texture.images[0]
            .iter()
            .map(|mip| mip.pixels.len())
            .sum();
        *remaining = remaining
            .checked_sub(bytes)
            .ok_or_else(|| Error::Format("scene textures exceed their budget".into()))?;
        Ok(Layer {
            object: 0,
            image: Image {
                size: Some(raster.size),
                anchor: raster.anchor,
                ..words.layer.clone()
            },
            shade: [1.0; 2],
            power: 1.0,
            texture: Arc::new(raster.texture),
            secondary: Vec::new(),
            fragment: None,
            blending: Blending::Translucent,
            fullscreen: false,
            effects,
            undrawn,
            sprite: false,
            compose: false,
            particles: None,
            child: None,
            leader: None,
            puppet: None,
            text: Some(Arc::new(lettering)),
        })
    }

    /// WE-ANDROID: the project font files the scene's text layers name but the project and assets don't have,
    /// each once, so the app can ask for them.
    pub fn missing_fonts(&self, scene: &crate::scene::Scene) -> Vec<String> {
        let mut out: Vec<String> = Vec::new();
        for object in &scene.objects {
            if let crate::scene::Object::Text(words) = object {
                let name = &words.font;
                if name.starts_with("systemfont_") || out.contains(name) {
                    continue;
                }
                if !matches!(self.try_file(name, text::FONT_BYTES), Ok(Some(_))) {
                    out.push(name.clone());
                }
            }
        }
        out
    }

    /// A font by the name a text layer gives, read once however many layers use it, its bytes
    /// counted against the scene's budget.
    /// WE-ANDROID: the fonts the project's properties hold or offer: font files and system fonts.
    fn font_names(&self) -> Vec<String> {
        let fontish = |value: &serde_json::Value| {
            value
                .as_str()
                .filter(|name| name.starts_with("fonts/") || name.starts_with("systemfont_"))
                .map(str::to_owned)
        };
        let mut names: Vec<String> = Vec::new();
        let mut add = |name: Option<String>| {
            if let Some(name) = name
                && !names.contains(&name)
            {
                names.push(name);
            }
        };
        for value in self.values.values() {
            add(fontish(value));
        }
        for property in &self.properties.properties {
            add(fontish(&property.default));
            if let crate::properties::Kind::Combo(choices) = &property.kind {
                for choice in choices {
                    add(fontish(&choice.value));
                }
            }
        }
        names
    }

    fn font(&self, name: &str, fonts: &mut Fonts, remaining: &mut usize) -> Result<FontArc, Error> {
        fonts
            .entry(name.to_owned())
            .or_insert_with(|| {
                let (font, size) = self.read_font(name).map_err(diagnostic)?;
                *remaining = remaining
                    .checked_sub(size)
                    .ok_or_else(|| format!("{name}: the scene's fonts exceed its budget"))?;
                Ok(font)
            })
            .clone()
            .map_err(Error::Format)
    }

    fn read_font(&self, name: &str) -> Result<(FontArc, usize), Error> {
        if let Some(system) = name.strip_prefix("systemfont_") {
            return text::system(system, |stock| Some(self.file(stock)?.into_owned()));
        }
        let bytes = self
            .try_file(name, text::FONT_BYTES)?
            .ok_or_else(|| Error::Format(format!("{name} isn't in the project")))?;
        let size = bytes.len();
        Ok((text::parse(bytes.into_owned())?, size))
    }
}
