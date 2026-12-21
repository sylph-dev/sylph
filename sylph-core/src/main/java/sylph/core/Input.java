package sylph.core;

import java.util.Locale;

/**
 * SNES Controller input port.
 * Ported from LakeSnes input.c (MIT License).
 */
public final class Input {
  public static final String[] BUTTON_NAMES = {
    "B", "Y", "Select", "Start", "Up", "Down", "Left", "Right", "A", "X", "L", "R"
  };

  // Standard SNES 16-bit shift register bit indices
  public static final int BTN_B = 15;
  public static final int BTN_Y = 14;
  public static final int BTN_SELECT = 13;
  public static final int BTN_START = 12;
  public static final int BTN_UP = 11;
  public static final int BTN_DOWN = 10;
  public static final int BTN_LEFT = 9;
  public static final int BTN_RIGHT = 8;
  public static final int BTN_A = 7;
  public static final int BTN_X = 6;
  public static final int BTN_L = 5;
  public static final int BTN_R = 4;

  public int type = 1;
  public boolean latchLine;
  public int currentState; // 16-bit mask
  public int latchedState; // 16-bit shift register

  public void reset() {
    latchLine = false;
    latchedState = 0;
  }

  public void latch(boolean value) {
    latchLine = value;
    if (latchLine) {
      latchedState = currentState & 0xffff;
    }
  }

  public int read() {
    if (latchLine) {
      latchedState = currentState & 0xffff;
    }
    int ret = (latchedState >>> 15) & 1;
    // Wait: let's check LakeSnes bit order vs auto-joypad read!
    // In LakeSnes input.c:
    //   uint8_t ret = input->latchedState & 1;
    //   input->latchedState >>= 1;
    //   input->latchedState |= 0x8000;
    // And in snes_other.c:
    //   snes->input1->currentState |= 1 << button;
    // And in snes.c snes_doAutoJoypad:
    //   for(int i = 0; i < 16; i++) {
    //     uint8_t val = input_read(snes->input1);
    //     snes->portAutoRead[0] |= ((val & 1) << (15 - i));
    //   }
    // Look at snes_doAutoJoypad:
    // i=0 (first bit shifted out of input_read, which is bit 0 of currentState) is placed at bit 15 of portAutoRead[0]!
    // So in LakeSnes:
    //   bit 0 of currentState -> bit 15 of $4218/$4219 (B)
    //   bit 1 of currentState -> bit 14 of $4218/$4219 (Y)
    //   bit 2 of currentState -> bit 13 (Select)
    //   bit 3 of currentState -> bit 12 (Start)
    //   bit 4 of currentState -> bit 11 (Up)
    //   bit 5 of currentState -> bit 10 (Down)
    //   bit 6 of currentState -> bit 9 (Left)
    //   bit 7 of currentState -> bit 8 (Right)
    //   bit 8 of currentState -> bit 7 (A)
    //   bit 9 of currentState -> bit 6 (X)
    //   bit 10 of currentState -> bit 5 (L)
    //   bit 11 of currentState -> bit 4 (R)
    // Let's preserve LakeSnes's exact shift direction so $4016 manual read and $4218 auto-joypad read match 100%!
    int bit = latchedState & 1;
    latchedState = (latchedState >>> 1) | 0x8000;
    return bit;
  }

  public static int buttonBitIndex(String name) {
    return switch (name.trim().toUpperCase(Locale.ROOT)) {
      case "B" -> 0;
      case "Y" -> 1;
      case "SELECT" -> 2;
      case "START" -> 3;
      case "UP" -> 4;
      case "DOWN" -> 5;
      case "LEFT" -> 6;
      case "RIGHT" -> 7;
      case "A" -> 8;
      case "X" -> 9;
      case "L" -> 10;
      case "R" -> 11;
      default -> throw new IllegalArgumentException("Unknown SNES button: " + name);
    };
  }

  public void setButton(int bitIndex, boolean pressed) {
    if (pressed) {
      currentState = (currentState | (1 << bitIndex)) & 0xffff;
    } else {
      currentState = (currentState & ~(1 << bitIndex)) & 0xffff;
    }
  }
}
