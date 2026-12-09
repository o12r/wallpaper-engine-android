//! Effects the scene's scripts show and hide, and the values scripts and timelines give them,
//! as it runs.

use std::collections::HashMap;

use super::Drawn;
use crate::scene::{Knob, Object, Scene};

/// Where what the scripts say about effects lands in the drawn layers.
#[derive(Default)]
pub(super) struct Wiring {
    /// For each of the scene's effects, as `Scene::effects` numbers them: the layers and
    /// steps that draw it.
    switches: Vec<Vec<(usize, usize)>>,
    /// For each effect value scripts or timelines drive, as `Scene::driven` lists them: the
    /// layers, steps and constants it sets.
    knobs: Vec<Vec<(usize, usize, usize)>>,
    /// For each instance override they drive, likewise: the particle layers it scales, which
    /// were made as their files leave them.
    tunes: Vec<Vec<(usize, &'static str)>>,
    /// Which of them is the bloom's strength, if scripts drive it.
    bloom: Option<usize>,
    /// WE-ANDROID: the scene settings they drive, by key, and where in `Scene::driven`.
    scene: Vec<(&'static str, usize)>,
    /// WE-ANDROID: the sounds whose volume they drive: the object and where.
    sounds: Vec<(usize, usize)>,
    /// WE-ANDROID: image layers' animation layers as the scene gives them, for each object
    /// with one scripts drive, and each driven value: where, the object, the animation
    /// layer and what of it.
    animations: HashMap<usize, Vec<(crate::puppet::Posed, bool)>>,
    animated: Vec<(usize, usize, usize, &'static str)>,
}

impl Wiring {
    pub fn new(scene: &Scene, layers: &[Drawn]) -> Self {
        let mut by_object: HashMap<usize, Vec<usize>> = HashMap::new();
        for (at, layer) in layers
            .iter()
            .enumerate()
            .filter(|(_, layer)| layer.chain.is_some())
        {
            by_object.entry(layer.object).or_default().push(at);
        }
        let chained = |object: usize| {
            by_object
                .get(&object)
                .into_iter()
                .flatten()
                .filter_map(|&at| Some((at, layers[at].chain.as_ref()?)))
        };
        let switches = scene
            .effects()
            .into_iter()
            .map(|(object, effect)| {
                chained(object)
                    .flat_map(|(at, chain)| {
                        chain
                            .steps_of(effect.index)
                            .map(move |(step, _)| (at, step))
                    })
                    .collect()
            })
            .collect();
        let knobs = scene
            .driven
            .iter()
            .map(|driven| match &driven.knob {
                Knob::Effect { effect, pass, name } => Some((driven.object, *effect, *pass, name)),
                Knob::Override(_) | Knob::Scene(_) | Knob::Animation { .. } | Knob::Volume => None,
            })
            .map(|knob| {
                let mut found = Vec::new();
                let Some((object, effect, pass, name)) = knob else {
                    return found;
                };
                for (at, chain) in chained(object) {
                    for (step, drawn) in chain.steps_of(effect) {
                        if drawn.pass != pass {
                            continue;
                        }
                        let keys = drawn.keys.iter().enumerate();
                        found.extend(
                            keys.filter(|(_, key)| key.as_deref() == Some(name.as_str()))
                                .map(|(constant, _)| (at, step, constant)),
                        );
                    }
                }
                found
            })
            .collect();
        let tunes = scene
            .driven
            .iter()
            .map(|driven| {
                let Knob::Override(key) = driven.knob else {
                    return Vec::new();
                };
                if !matches!(scene.objects.get(driven.object), Some(Object::Particles(_))) {
                    return Vec::new();
                }
                layers
                    .iter()
                    .enumerate()
                    .filter(|(_, layer)| layer.object == driven.object && layer.swarm.is_some())
                    .map(|(at, _)| (at, key))
                    .collect()
            })
            .collect();
        // WE-ANDROID
        let mut scenic = Vec::new();
        let mut sounds = Vec::new();
        let mut animated = Vec::new();
        let mut animations = HashMap::new();
        for (slot, driven) in scene.driven.iter().enumerate() {
            match &driven.knob {
                Knob::Scene(key) => scenic.push((*key, slot)),
                Knob::Volume => sounds.push((driven.object, slot)),
                Knob::Animation { layer, key } => {
                    animated.push((slot, driven.object, *layer, *key));
                    if let Some(held) = scene.animation_layers.get(driven.object) {
                        animations.insert(driven.object, held.clone());
                    }
                }
                _ => {}
            }
        }
        Wiring {
            scene: scenic,
            sounds,
            animations,
            animated,
            switches,
            knobs,
            tunes,
            bloom: scene
                .driven
                .iter()
                .position(|driven| driven.knob == Knob::Scene("bloomstrength")),
        }
    }

    /// The bloom's strength as the scripts now have it, if they drive it.
    pub fn bloom(&self, values: &[[f32; 4]]) -> Option<f32> {
        values.get(self.bloom?).map(|value| value[0])
    }

    /// WE-ANDROID: a scene setting as the scripts now have it, if they drive it.
    pub fn setting(&self, values: &[[f32; 4]], key: &str) -> Option<[f32; 4]> {
        let &(_, slot) = self.scene.iter().find(|(name, _)| *name == key)?;
        values.get(slot).copied()
    }

    /// WE-ANDROID: each driven sound's object and volume, as the scripts now have them.
    pub fn volumes(&self, values: &[[f32; 4]]) -> Vec<(usize, f32)> {
        self.sounds
            .iter()
            .filter_map(|&(object, slot)| Some((object, values.get(slot)?[0].max(0.0))))
            .collect()
    }

    /// WE-ANDROID: gives puppets the animation layers' rates, blends and visibility the
    /// scripts now have.
    pub fn pose(&self, layers: &mut [Drawn], values: &[[f32; 4]]) {
        for (&object, held) in &self.animations {
            let mut now = held.clone();
            for &(slot, at, layer, key) in &self.animated {
                let (Some(entry), Some(value)) = (now.get_mut(layer), values.get(slot)) else {
                    continue;
                };
                if at != object {
                    continue;
                }
                match key {
                    "rate" => entry.0.rate = value[0],
                    "blend" => entry.0.blend = value[0].clamp(0.0, 1.0),
                    _ => entry.1 = value[0] != 0.0,
                }
            }
            let playing: Vec<_> = now
                .into_iter()
                .filter(|(_, shown)| *shown)
                .map(|(posed, _)| posed)
                .collect();
            for layer in layers.iter_mut().filter(|layer| layer.object == object) {
                if let Some(rig) = layer.rig.as_mut() {
                    rig.play(&playing);
                }
            }
        }
    }

    /// Shows and hides effects and sets their values as the scripts now have them; a layer
    /// whose effects change draws them again.
    pub fn apply(&self, layers: &mut [Drawn], shown: &[bool], values: &[[f32; 4]]) {
        for (switch, &on) in self.switches.iter().zip(shown) {
            for &(at, step) in switch {
                if let Some(chain) = layers[at].chain.as_mut() {
                    chain.show(step, on);
                }
            }
        }
        for (knob, &numbers) in self.knobs.iter().zip(values) {
            for &(at, step, constant) in knob {
                if let Some(chain) = layers[at].chain.as_mut() {
                    chain.set(step, constant, numbers);
                }
            }
        }
        for (tune, &[value, ..]) in self.tunes.iter().zip(values) {
            for &(at, key) in tune {
                if let Some(swarm) = &layers[at].swarm {
                    swarm.tune(key, value);
                }
            }
        }
        for switch in &self.switches {
            for &(at, _) in switch {
                let layer = &mut layers[at];
                if let Some(chain) = &layer.chain {
                    layer.step.inputs[0].texture = chain.result();
                }
            }
        }
    }
}
