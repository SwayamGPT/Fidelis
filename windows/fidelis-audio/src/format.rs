//! PCM stream format shared by the producer (Kotlin decoder) and the render core.

/// Integer or float PCM as it travels from the decoder to the device.
#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct PcmFormat {
    pub sample_rate: u32,
    /// Bits per sample in memory (16, 24 or 32).
    pub container_bits: u16,
    /// Meaningful bits (e.g. 24 inside a 32-bit container).
    pub valid_bits: u16,
    pub channels: u16,
    /// 0 = integer PCM, 1 = IEEE float. Bit-perfect playback always uses integer.
    pub is_float: u16,
}

impl PcmFormat {
    pub const fn new(sample_rate: u32, container_bits: u16, valid_bits: u16, channels: u16) -> Self {
        Self { sample_rate, container_bits, valid_bits, channels, is_float: 0 }
    }

    pub fn bytes_per_frame(&self) -> usize {
        self.channels as usize * self.container_bits as usize / 8
    }

    /// Rejects formats the engine will never open.
    pub fn validate(&self) -> Result<(), &'static str> {
        if !(8_000..=768_000).contains(&self.sample_rate) {
            return Err("sample rate out of range");
        }
        if !matches!(self.container_bits, 16 | 24 | 32) {
            return Err("container must be 16, 24 or 32 bits");
        }
        if self.valid_bits == 0 || self.valid_bits > self.container_bits {
            return Err("valid bits must be 1..=container bits");
        }
        if self.channels == 0 || self.channels > 8 {
            return Err("channels must be 1..=8");
        }
        if self.is_float > 1 || (self.is_float == 1 && self.container_bits != 32) {
            return Err("float PCM must be 32-bit");
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frame_size() {
        assert_eq!(PcmFormat::new(96_000, 24, 24, 2).bytes_per_frame(), 6);
        assert_eq!(PcmFormat::new(44_100, 16, 16, 2).bytes_per_frame(), 4);
        assert_eq!(PcmFormat::new(192_000, 32, 24, 2).bytes_per_frame(), 8);
    }

    #[test]
    fn validation() {
        assert!(PcmFormat::new(96_000, 24, 24, 2).validate().is_ok());
        assert!(PcmFormat::new(96_000, 20, 20, 2).validate().is_err());
        assert!(PcmFormat::new(96_000, 16, 24, 2).validate().is_err());
        assert!(PcmFormat::new(1_000, 16, 16, 2).validate().is_err());
    }
}
