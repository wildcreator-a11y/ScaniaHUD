#include <SPI.h>
#include <mcp2515.h>
#include "driver/twai.h"
#include <WiFi.h>
#include <WebServer.h>
#include <Preferences.h>

const char* AP_SSID = "Scania_Bridge";
const char* AP_PASS = "12345678";
WebServer server(80);
Preferences prefs;

#define MCP_CS_PIN   15
#define SPI_SCK_PIN  18
#define SPI_MISO_PIN 19
#define SPI_MOSI_PIN 23
#define TWAI_TX_PIN  GPIO_NUM_4
#define TWAI_RX_PIN  GPIO_NUM_5
#define PIN_OUT_ACC  25
#define PIN_OUT_ILL  26
#define PIN_OUT_REV  27
#define ACC_OFF_DELAY_MS   4000
#define USB_TX_INTERVAL_MS 150

MCP2515 *mcp2515 = nullptr;
struct can_frame canMsgScania;

struct ScaniaState {
  bool ign_on = false;
  bool acc_radio_mode = false;
  bool engine_running = false;
  bool ill_on = false;
  bool rev_on = false;
  bool park_brake = false;
  bool brake_pedal = false;
  bool clutch_pedal = false;
  uint8_t speed_kmh = 0;
  uint8_t cruise_set_kmh = 0;
  float ambient_temp_c = 20.0f;
  float baro_kpa = 100.0f;
  uint16_t axle_weight_kg[3] = {0, 0, 0};
  uint32_t total_distance_m = 0;
  uint32_t trip_distance_m = 0;
  uint8_t ill_percent = 100;
  uint8_t lights_mask = 0;
  uint32_t can_rx_count = 0;
} truck;

struct BridgeConfig {
  uint8_t icl_mode = 1;
  char custom_text[36] = "SCANIA R440";
  bool speed_override = false;
  uint8_t test_speed_kmh = 60;
  bool test_engine_on = false;
  bool force_acc = false;
  bool force_ill = false;
  bool force_rev = false;
} cfg;

struct MediaState {
  uint8_t source = 0x01;
  uint8_t volume = 18;
  char station[9] = "ANDROID ";
  char freq[9]    = "MEDIA   ";
  char title[64]  = "Scania R440 HUD Ready";
  uint8_t scrollOffset = 0;
  unsigned long lastScrollTime = 0;
} media;
unsigned long lastIgnActiveTime = 0;
unsigned long ignTurnedOnTime = 0;
bool prevIgnOn = false;
unsigned long lastUsbTxTime = 0;
unsigned long lastUsbRxTime = 0;
uint32_t usbCmdRxCount = 0;
unsigned long lastAus100msTime = 0;
unsigned long lastAus500msTime = 0;
unsigned long lastAus1000msTime = 0;
unsigned long lastUartTxTime = 0;
uint8_t ausCyclePhase = 0;
char usbRxBuf[160];
uint8_t usbRxIdx = 0;

void loadSettings() {
  prefs.begin("scania_cfg", true);
  cfg.icl_mode = prefs.getUChar("icl_mode", 1);
  String ct = prefs.getString("ctext", "SCANIA R440");
  strncpy(cfg.custom_text, ct.c_str(), sizeof(cfg.custom_text) - 1);
  cfg.custom_text[sizeof(cfg.custom_text) - 1] = '\0';
  prefs.end();
}

void saveSettings() {
  prefs.begin("scania_cfg", false);
  prefs.putUChar("icl_mode", cfg.icl_mode);
  prefs.putString("ctext", cfg.custom_text);
  prefs.end();
}

void processUsbCommand(const char *line) {
  usbCmdRxCount++;
  lastUsbRxTime = millis();
  if (strncmp(line, "TXT:", 4) == 0) {
    const char *payload = line + 4;
    const char *p1 = strchr(payload, '|');
    if (p1 != nullptr) {
      const char *p2 = strchr(p1 + 1, '|');
      if (p2 != nullptr) {
        size_t len1 = p1 - payload;
        size_t len2 = p2 - (p1 + 1);
        const char *s3 = p2 + 1;
        for (int i = 0; i < 8; i++) media.station[i] = (i < (int)len1) ? payload[i] : ' ';
        media.station[8] = '\0';
        for (int i = 0; i < 8; i++) media.freq[i] = (i < (int)len2) ? p1[1 + i] : ' ';
        media.freq[8] = '\0';
        if (strncmp(media.title, s3, sizeof(media.title) - 1) != 0) {
          strncpy(media.title, s3, sizeof(media.title) - 1);
          media.title[sizeof(media.title) - 1] = '\0';
          media.scrollOffset = 0;
          media.lastScrollTime = millis();
        }
      }
    }
  } else if (strncmp(line, "SRC:", 4) == 0) {
    media.source = (uint8_t)atoi(line + 4);
  } else if (strncmp(line, "VOL:", 4) == 0) {
    media.volume = (uint8_t)constrain(atoi(line + 4), 1, 32);
  }
}

void handleUsbBridge(unsigned long now, bool acc_active, bool ill_active, bool rev_active) {
  while (Serial.available()) {
    char c = (char)Serial.read();
    if (c == '\n' || c == '\r') {
      if (usbRxIdx > 0) {
        usbRxBuf[usbRxIdx] = '\0';
        processUsbCommand(usbRxBuf);
        usbRxIdx = 0;
      }
    } else if (usbRxIdx < sizeof(usbRxBuf) - 1) {
      usbRxBuf[usbRxIdx++] = c;
    } else {
      usbRxIdx = 0;
    }
  }
  if (now - lastUsbTxTime >= USB_TX_INTERVAL_MS) {
    lastUsbTxTime = now;
    uint8_t activeSpd = cfg.speed_override ? cfg.test_speed_kmh : truck.speed_kmh;
    Serial.printf("{\"ign\":%d,\"eng\":%d,\"spd\":%d,\"cc\":%d,\"temp\":%.1f,\"baro\":%.1f,"
                  "\"ax0\":%d,\"ax1\":%d,\"ax2\":%d,\"odo\":%lu,\"trip\":%lu,"
                  "\"ill_pct\":%d,\"acc\":%d,\"ill\":%d,\"rev\":%d,\"brk\":%d,"
                  "\"lmask\":%d,\"ped_b\":%d,\"ped_c\":%d}\n",
                  truck.ign_on ? 1 : 0, truck.engine_running ? 1 : 0, activeSpd, truck.cruise_set_kmh,
                  truck.ambient_temp_c, truck.baro_kpa,
                  truck.axle_weight_kg[0], truck.axle_weight_kg[1], truck.axle_weight_kg[2],
                  (unsigned long)(truck.total_distance_m / 1000UL),
                  (unsigned long)(truck.trip_distance_m / 100UL),
                  truck.ill_percent, acc_active ? 1 : 0, ill_active ? 1 : 0, rev_active ? 1 : 0,
                  truck.park_brake ? 1 : 0,
                  truck.lights_mask, truck.brake_pedal ? 1 : 0, truck.clutch_pedal ? 1 : 0);
  }
}
void sendCanExt(uint32_t id, uint8_t dlc, const uint8_t *data) {
  if (mcp2515 == nullptr) return;
  struct can_frame f;
  f.can_id = id | CAN_EFF_FLAG;
  f.can_dlc = dlc;
  memcpy(f.data, data, dlc);
  mcp2515->sendMessage(&f);
}

size_t utf8ToCp1251(const char *src, uint8_t *dst, size_t maxOut) {
  size_t i = 0, out = 0;
  while (src[i] != '\0' && out < maxOut) {
    uint8_t c = (uint8_t)src[i];
    if (c < 0x80) {
      dst[out++] = (c >= 0x20) ? c : 0x20;
      i++;
    } else if ((c == 0xD0 || c == 0xD1) && src[i + 1] != '\0') {
      uint8_t c2 = (uint8_t)src[i + 1];
      if (c == 0xD0) {
        if (c2 == 0x81) dst[out++] = 0xA8;
        else if (c2 >= 0x90 && c2 <= 0xBF) dst[out++] = c2 + 0x30;
        else dst[out++] = 0x20;
      } else {
        if (c2 == 0x91) dst[out++] = 0xB8;
        else if (c2 >= 0x80 && c2 <= 0x8F) dst[out++] = c2 + 0x70;
        else dst[out++] = 0x20;
      }
      i += 2;
    } else {
      if ((c & 0xE0) == 0xC0) i += 2;
      else if ((c & 0xF0) == 0xE0) i += 3;
      else if ((c & 0xF8) == 0xF0) i += 4;
      else i++;
      dst[out++] = 0x20;
    }
  }
  return out;
}

void sendAus4BamCp1251(uint8_t fieldTag, const uint8_t *cpData, size_t strLen) {
  if (strLen > 34) strLen = 34;
  uint8_t totalBytes = 5 + (uint8_t)strLen;
  uint8_t totalPackets = (totalBytes + 6) / 7;
  uint8_t payload[42];
  memset(payload, 0xFF, sizeof(payload));
  payload[0] = fieldTag;
  payload[1] = 0xFC;
  payload[2] = 0xFF;
  payload[3] = 0xFF;
  payload[4] = 0xFF;
  memcpy(&payload[5], cpData, strLen);

  uint8_t bamHdr[8] = {0x20, totalBytes, 0x00, totalPackets, 0xFF, 0x0E, 0xFF, 0x01};
  sendCanExt(0x18ECFF4C, 8, bamHdr);

  for (uint8_t pkt = 1; pkt <= totalPackets; pkt++) {
    uint8_t dt[8];
    dt[0] = pkt;
    for (uint8_t b = 0; b < 7; b++) dt[1 + b] = payload[(pkt - 1) * 7 + b];
    sendCanExt(0x18EBFF4C, 8, dt);
  }
}

void processAus4Emulation(unsigned long now) {
  if (cfg.icl_mode == 0 || !truck.ign_on || mcp2515 == nullptr) return;
  if (now - ignTurnedOnTime < 2000) {
    if (now - lastAus500msTime >= 500) {
      lastAus500msTime = now;
      const uint8_t d_wake[6] = {0xFF, 0xFD, 0xFF, 0xFF, 0xFF, 0xFF};
      sendCanExt(0x19FF0E4C, 6, d_wake);
    }
    return;
  }

  const char *activeLongStr  = (cfg.icl_mode == 1) ? media.title   : cfg.custom_text;
  const char *activeShortStr = (cfg.icl_mode == 1) ? media.station : "SCANIA  ";
  const char *activeFreqStr  = (cfg.icl_mode == 1) ? media.freq    : "BRIDGE  ";

  uint8_t cpLong[64], cpShort[8], cpFreq[8];
  size_t fullLen = utf8ToCp1251(activeLongStr, cpLong, sizeof(cpLong));
  memset(cpShort, 0x20, 8);
  size_t shortLen = utf8ToCp1251(activeShortStr, cpShort, 8);
  memset(cpFreq, 0x20, 8);
  size_t freqLen = utf8ToCp1251(activeFreqStr, cpFreq, 8);

  size_t viewLen = fullLen;
  const uint8_t *viewPtr = cpLong;
  if (fullLen > 12) {
    if (now - media.lastScrollTime >= 1500) {
      media.lastScrollTime = now;
      media.scrollOffset = (media.scrollOffset + 1) % fullLen;
    }
    viewPtr = cpLong + media.scrollOffset;
    viewLen = fullLen - media.scrollOffset;
  }

  if (now - lastAus100msTime >= 100) {
    lastAus100msTime = now;
    const uint8_t d_ff[8]   = {0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF};
    const uint8_t d_0d4c[8] = {0x41, 0x45, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF};
    sendCanExt(0x19FF074C, 8, d_ff);
    sendCanExt(0x19FF0B4C, 8, d_ff);
    sendCanExt(0x19FF0D4C, 8, d_0d4c);
  }

  if (now - lastAus500msTime >= 500) {
    lastAus500msTime = now;
    if (media.source == 0x01) {
      const uint8_t d_0e_fm[7] = {0x26, 0xFC, 0xFF, 0xFF, 0xFF, 'F', 'M'};
      sendCanExt(0x19FF0E4C, 7, d_0e_fm);
    } else {
      const uint8_t d_0e_on[6] = {0xFF, 0xFD, 0xFF, 0xFF, 0xFF, 0xFF};
      sendCanExt(0x19FF0E4C, 6, d_0e_on);
    }
    ausCyclePhase = (ausCyclePhase + 1) % 3;
    if (ausCyclePhase == 0)      sendAus4BamCp1251(0x20, cpShort, shortLen);
    else if (ausCyclePhase == 1) sendAus4BamCp1251(0x24, cpFreq, freqLen);
    else                         sendAus4BamCp1251(0x2A, viewPtr, viewLen);
  }

  if (now - lastAus1000msTime >= 1000) {
    lastAus1000msTime = now;
    const uint8_t d_00[8] = {0x55, 0x00, 0x01, 0xF0, 0xFF, 0xFF, 0xFF, 0xFF};
    const uint8_t d_01[8] = {0x00, 0x00, 0x00, 0xF0, 0xFF, 0xFF, 0xFF, 0xFF};
    const uint8_t d_02[8] = {0x01, 0xFC, 0x01, 0x00, 0x00, 0xFF, 0xFF, 0xFF};
    const uint8_t d_03[8] = {0x00, 0xF0, 0x01, 0x00, 0xFF, 0xFF, 0xFF, 0xFF};
    const uint8_t d_04[8] = {0xC1, 0xD5, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF};
    sendCanExt(0x19FF004C, 8, d_00);
    sendCanExt(0x19FF014C, 8, d_01);
    sendCanExt(0x19FF024C, 8, d_02);
    sendCanExt(0x19FF034C, 8, d_03);
    sendCanExt(0x19FF044C, 8, d_04);
    sendCanExt(0x19FF054C, 8, d_04);
    sendCanExt(0x18FFD14C, 8, cpShort);
    uint8_t volByte = 0x7D + constrain(media.volume, 1, 32);
    uint8_t stateByte = (media.source == 0x20 || media.source == 0x30) ? 0xF2 : 0xFF;
    uint8_t d_09[8] = {volByte, 0xFC, stateByte, 0xFC, 0xC1, 0xFF, media.source, 0xFF};
    sendCanExt(0x19FF094C, 8, d_09);
  }
}
uint8_t calcRaiseChecksum(const uint8_t *buf, uint8_t lenWithCmdAndLen) {
  uint8_t sum = 0;
  for (uint8_t i = 0; i < lenWithCmdAndLen; i++) sum += buf[i];
  return (sum ^ 0xFF);
}

void sendRaisePacket(uint8_t cmd, const uint8_t *payload, uint8_t payloadLen) {
  uint8_t frame[36];
  if (payloadLen > 30) return;
  frame[0] = 0x2E;
  frame[1] = cmd;
  frame[2] = payloadLen;
  for (uint8_t i = 0; i < payloadLen; i++) frame[3 + i] = payload[i];
  frame[3 + payloadLen] = calcRaiseChecksum(&frame[1], payloadLen + 2);
  Serial2.write(frame, payloadLen + 4);
}

void updateUartRadioTelemetry(bool illState, bool revState) {
  // 1. Версия CAN-адаптера (CMD 0x30)
  const uint8_t verStr[16] = {'V','W','-','P','Q','-','S','C','A','N','I','A','2','0',' ',' '};
  sendRaisePacket(0x30, verStr, 16);

  // 2. Статус авто: задний ход, ручник, габариты (CMD 0x24)
  uint8_t st[2] = {0x00, 0x00};
  if (revState)         st[0] |= (1 << 0);
  if (truck.park_brake) st[0] |= (1 << 1);
  if (illState)         st[0] |= (1 << 2);
  sendRaisePacket(0x24, st, 2);

  // 3. Наружная температура для VW PQ / Passat B7 (CMD 0x27: байт 0 = Temp_C + 40, байт 1 = 0x00 -> °C)
  int8_t tC = (int8_t)round(truck.ambient_temp_c);
  uint8_t tempPq[2] = {(uint8_t)(tC + 40), 0x00};
  sendRaisePacket(0x27, tempPq, 2);
}


void handleRadioUart() {
  static uint8_t rxBuf[48];
  static uint8_t rxIdx = 0;
  static uint8_t pktLen = 0;

  while (Serial2.available()) {
    uint8_t b = Serial2.read();
    if (rxIdx == 0) {
      if (b != 0x2E) continue;
      rxBuf[rxIdx++] = b;
      pktLen = 0;
      continue;
    }
    rxBuf[rxIdx++] = b;
    if (rxIdx == 3) {
      pktLen = rxBuf[2] + 4;
      if (pktLen > sizeof(rxBuf) || pktLen < 4) rxIdx = 0;
    } else if (pktLen > 0 && rxIdx >= pktLen) {
      if (rxBuf[pktLen - 1] == calcRaiseChecksum(&rxBuf[1], pktLen - 2)) {
        uint8_t cmd = rxBuf[1];
        if (cmd == 0x90) {
          const uint8_t verStr[16] = {'V','W','-','M','Q','B','-','S','C','A','N','I','A','2','0',' '};
          sendRaisePacket(0x30, verStr, 16);
        } else if (cmd == 0xA7 && rxBuf[2] >= 1) {
          uint8_t srcCode = rxBuf[3];
          if (srcCode == 0x00 || srcCode == 0x01)      media.source = 0x01;
          else if (srcCode == 0x04 || srcCode == 0x08) media.source = 0x20;
          else if (srcCode == 0x06 || srcCode == 0x0B) media.source = 0x30;
        }
      }
      rxIdx = 0;
      pktLen = 0;
    }
  }
}
void parseScaniaCAN(const struct can_frame &frame) {
  truck.can_rx_count++;
  uint32_t id = frame.can_id & CAN_EFF_MASK;

  switch (id) {
    case 0x0CFF3127:
      if (frame.can_dlc >= 4) {
        if (frame.data[2] == 0x00 && frame.data[3] == 0xC0) {
          truck.ign_on = true;
          lastIgnActiveTime = millis();
        } else if (frame.data[2] == 0xFF) {
          truck.ign_on = false;
        }
      }
      break;

    case 0x0CFF6327:
      if (frame.can_dlc >= 3) {
        uint8_t b0 = frame.data[0];
        truck.acc_radio_mode = (b0 == 0x3D || b0 == 0x3C || b0 == 0x30 || b0 == 0x34);
        truck.engine_running = (b0 == 0x34);
        if (truck.acc_radio_mode || truck.engine_running) {
          lastIgnActiveTime = millis();
        }
      }
      break;

    case 0x18D0FF17:
      if (frame.can_dlc >= 1 && frame.data[0] <= 250) {
        truck.ill_percent = (uint8_t)(frame.data[0] * 0.4f);
      }
      break;

    case 0x18FFB11E:
      if (frame.can_dlc >= 8) {
        uint8_t rev_bits = (frame.data[1] >> 4) & 0x03;
        truck.rev_on = (rev_bits == 0x01);

        bool pos_lights_on = ((frame.data[6] & 0x10) != 0);
        bool drl_active    = ((frame.data[4] & 0x05) != 0);
        bool dipped_on     = (((frame.data[0] >> 2) & 0x03) == 0x01);
        bool main_beam_on  = ((frame.data[0] & 0x03) == 0x01);
        bool beams_on      = (dipped_on || main_beam_on);

        truck.ill_on = (pos_lights_on && !drl_active) || beams_on;

        uint8_t mask = 0;
        if (drl_active)    mask |= (1 << 0);
        if (pos_lights_on) mask |= (1 << 1);
        if (dipped_on)     mask |= (1 << 2);
        if (main_beam_on)  mask |= (1 << 3);
        if (truck.rev_on)  mask |= (1 << 4);
        truck.lights_mask = mask;
      }
      break;

    case 0x18FEF127:
      if (frame.can_dlc >= 6) {
        uint16_t raw_speed = ((uint16_t)frame.data[2] << 8) | frame.data[1];
        if (raw_speed < 0xFA00) {
          truck.speed_kmh = (uint8_t)((raw_speed / 256.0f) + 0.5f);
        } else {
          truck.speed_kmh = 0;
        }
        truck.park_brake   = (((frame.data[0] >> 2) & 0x03) == 0x01);
        truck.brake_pedal  = (((frame.data[3] >> 4) & 0x03) == 0x01);
        truck.clutch_pedal = (((frame.data[3] >> 6) & 0x03) == 0x01);
        truck.cruise_set_kmh = (frame.data[5] < 0xFA) ? frame.data[5] : 0;
      }
      break;

    case 0x18FEF527:
      if (frame.can_dlc >= 5) {
        if (frame.data[0] < 0xFA) truck.baro_kpa = frame.data[0] * 0.5f;
        uint16_t raw_temp = ((uint16_t)frame.data[4] << 8) | frame.data[3];
        if (raw_temp < 0xFA00) truck.ambient_temp_c = (raw_temp * 0.03125f) - 273.0f;
      }
      break;

    case 0x18FEEA2F:
      if (frame.can_dlc >= 3) {
        uint16_t raw_w = ((uint16_t)frame.data[2] << 8) | frame.data[1];
        uint16_t kg = (raw_w < 0xFA00) ? (uint16_t)(raw_w * 0.5f) : 0;
        if (frame.data[0] == 0x0F) truck.axle_weight_kg[0] = kg;
        else if (frame.data[0] == 0x1F) truck.axle_weight_kg[1] = kg;
        else if (frame.data[0] == 0x2F) truck.axle_weight_kg[2] = kg;
      }
      break;

    case 0x18FEC1EE:
      if (frame.can_dlc >= 8) {
        uint32_t tot = ((uint32_t)frame.data[3] << 24) | ((uint32_t)frame.data[2] << 16) |
                       ((uint32_t)frame.data[1] << 8)  | (uint32_t)frame.data[0];
        uint32_t trp = ((uint32_t)frame.data[7] << 24) | ((uint32_t)frame.data[6] << 16) |
                       ((uint32_t)frame.data[5] << 8)  | (uint32_t)frame.data[4];
        if (tot < 0xFA000000UL) truck.total_distance_m = tot * 5UL;
        if (trp < 0xFA000000UL) truck.trip_distance_m  = trp * 5UL;
      }
      break;
  }
}

void handleEOBD() {
  uint8_t activeSpeed = cfg.speed_override ? cfg.test_speed_kmh : truck.speed_kmh;
  bool activeEngine   = cfg.speed_override ? cfg.test_engine_on : truck.engine_running;

  twai_message_t rx_msg;
  while (twai_receive(&rx_msg, 0) == ESP_OK) {
    if (!rx_msg.extd && (rx_msg.identifier == 0x7DF || rx_msg.identifier == 0x7E0)) {
      if (rx_msg.data_length_code >= 3 && rx_msg.data[1] == 0x01) {
        uint8_t pid = rx_msg.data[2];
        twai_message_t tx_msg = {};
        tx_msg.identifier = 0x7E8;
        tx_msg.extd = 0;
        tx_msg.data_length_code = 8;

        switch (pid) {
          case 0x00:
            tx_msg.data[0] = 0x06; tx_msg.data[1] = 0x41; tx_msg.data[2] = 0x00;
            tx_msg.data[3] = 0x08; tx_msg.data[4] = 0x18;
            twai_transmit(&tx_msg, pdMS_TO_TICKS(5));
            break;
          case 0x0D:
            tx_msg.data[0] = 0x03; tx_msg.data[1] = 0x41; tx_msg.data[2] = 0x0D;
            tx_msg.data[3] = activeSpeed;
            twai_transmit(&tx_msg, pdMS_TO_TICKS(5));
            break;
          case 0x0C: {
            uint16_t rpm_val = activeEngine ? (650 * 4) : 0;
            tx_msg.data[0] = 0x04; tx_msg.data[1] = 0x41; tx_msg.data[2] = 0x0C;
            tx_msg.data[3] = (rpm_val >> 8) & 0xFF;
            tx_msg.data[4] = rpm_val & 0xFF;
            twai_transmit(&tx_msg, pdMS_TO_TICKS(5));
            break;
          }
          case 0x05:
            tx_msg.data[0] = 0x03; tx_msg.data[1] = 0x41; tx_msg.data[2] = 0x05;
            tx_msg.data[3] = activeEngine ? (85 + 40) : ((int8_t)truck.ambient_temp_c + 40);
            twai_transmit(&tx_msg, pdMS_TO_TICKS(5));
            break;
          case 0x42: {
            uint16_t volt_mv = activeEngine ? 14200 : 12400;
            tx_msg.data[0] = 0x04; tx_msg.data[1] = 0x41; tx_msg.data[2] = 0x42;
            tx_msg.data[3] = (volt_mv >> 8) & 0xFF;
            tx_msg.data[4] = volt_mv & 0xFF;
            twai_transmit(&tx_msg, pdMS_TO_TICKS(5));
            break;
          }
        }
      }
    }
  }
}

const char INDEX_HTML[] PROGMEM = R"rawliteral(
<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Scania R440 Bridge</title><style>
body{font-family:sans-serif;background:#121417;color:#e4e6eb;margin:0;padding:12px}
h2{font-size:16px;margin:0 0 10px;color:#00e676;border-bottom:1px solid #2c3035;padding-bottom:5px}
.card{background:#1c1f24;border-radius:8px;padding:12px;margin-bottom:10px}
.grid{display:grid;grid-template-columns:1fr 1fr;gap:8px}
.item{background:#252930;padding:8px;border-radius:6px}
.lbl{font-size:11px;color:#90959e}.val{font-size:15px;font-weight:700;margin-top:2px}
.on{color:#00e676}.off{color:#868e96}.warn{color:#fcc419}
label{display:block;font-size:12px;margin:8px 0 3px;color:#adb5bd}
input[type=text],select{width:100%;box-sizing:border-box;padding:7px;border-radius:5px;border:1px solid #373b42;background:#252930;color:#fff}
input[type=range]{width:100%}.row{display:flex;gap:12px;margin-top:8px}
button{background:#00c853;color:#000;border:none;padding:9px;border-radius:6px;font-weight:700;width:100%;margin-top:8px}
.chk{display:flex;align-items:center;gap:8px;margin:6px 0;font-size:13px}
.mono{font-family:monospace;font-size:12px;color:#00e676;word-break:break-all}
</style></head><body>
<div class="card"><h2>Scania CAN & Диагностика</h2><div class="grid">
<div class="item"><div class="lbl">Зажигание / Мотор</div><div class="val" id="ign_eng">-</div></div>
<div class="item"><div class="lbl">Скорость (CAN / HUD)</div><div class="val" id="spd">-</div></div>
<div class="item"><div class="lbl">Выходы +12V</div><div class="val" id="outs">-</div></div>
<div class="item"><div class="lbl">Воздух / Давление</div><div class="val" id="tmp_baro">-</div></div>
<div class="item"><div class="lbl">Оси 1 / 2 / 3 (т)</div><div class="val" id="axles">-</div></div>
<div class="item"><div class="lbl">Одометр / Подсветка</div><div class="val" id="odo_ill">-</div></div>
<div class="item"><div class="lbl">CAN Scania пакетов</div><div class="val" id="can_cnt">0</div></div>
<div class="item"><div class="lbl">Связь с Android USB</div><div class="val" id="usb_st">-</div></div>
</div><div class="item" style="margin-top:8px"><div class="lbl">Текущая строка для приборки</div><div class="mono" id="icl_str">-</div></div></div>
<div class="card"><h2>Настройки вывода на приборку Scania</h2>
<label>Источник данных для приборной панели:</label>
<select id="icl_mode" onchange="sendCfg()">
<option value="1">Автоматически из Android-приложения (треки/радио)</option>
<option value="2">Свой фиксированный текст / бегущая строка</option>
<option value="0">Отключено (не отправлять в приборку)</option></select>
<label>Свой текст (если выбран режим 2, до 34 симв.):</label>
<input type="text" id="ctext" maxlength="34" value="SCANIA R440">
<button onclick="sendCfg()">Сохранить настройки в память ESP32</button></div>
<div class="card"><h2>Тест проектора HUD и выходов +12V</h2>
<div class="chk"><input type="checkbox" id="spd_ov" onchange="sendCfg()"> Эмуляция скорости для HUD</div>
<div class="chk"><input type="checkbox" id="eng_ov" onchange="sendCfg()"> Эмуляция 650 об/мин</div>
<label>Скорость HUD: <b id="spd_val">60</b> км/ч</label>
<input type="range" id="spd_rng" min="0" max="150" value="60" oninput="document.getElementById('spd_val').innerText=this.value" onchange="sendCfg()">
<div class="row">
<label><input type="checkbox" id="f_acc" onchange="sendCfg()"> ACC</label>
<label><input type="checkbox" id="f_ill" onchange="sendCfg()"> ILL</label>
<label><input type="checkbox" id="f_rev" onchange="sendCfg()"> REV</label>
</div></div>
<script>
let firstLoad=true;
function updateStatus(){
fetch('/api/status').then(r=>r.json()).then(d=>{
document.getElementById('ign_eng').innerHTML=`<span class="${d.ign?'on':'off'}">IGN:${d.ign?1:0}</span> / <span class="${d.eng?'on':'off'}">ENG:${d.eng?1:0}</span>`;
document.getElementById('spd').innerText=`${d.spd} / ${d.hud_spd} км/ч`;
document.getElementById('outs').innerHTML=`<span class="${d.acc?'on':'off'}">ACC:${d.acc?1:0}</span> <span class="${d.ill?'on':'off'}">ILL:${d.ill?1:0}</span> <span class="${d.rev?'warn':'off'}">REV:${d.rev?1:0}</span>`;
document.getElementById('tmp_baro').innerText=`${d.temp.toFixed(1)}°C | ${d.baro.toFixed(0)} кПа`;
document.getElementById('axles').innerText=`${(d.ax0/1000).toFixed(2)} / ${(d.ax1/1000).toFixed(2)} / ${(d.ax2/1000).toFixed(2)}`;
document.getElementById('odo_ill').innerText=`${d.odo} км | ${d.ill_pct}%`;
document.getElementById('can_cnt').innerText=d.can_cnt;
document.getElementById('usb_st').innerHTML=d.usb_ok?`<span class="on">АКТИВНА (${d.usb_cnt})</span>`:`<span class="off">Ожидание (${d.usb_cnt})</span>`;
document.getElementById('icl_str').innerText=d.icl_str;
if(firstLoad){firstLoad=false;document.getElementById('icl_mode').value=d.icl_mode;document.getElementById('ctext').value=d.ctext;}
}).catch(()=>{});}
function sendCfg(){
const p=new URLSearchParams({
icl_mode:document.getElementById('icl_mode').value,ctext:document.getElementById('ctext').value,
spd_ov:document.getElementById('spd_ov').checked?1:0,eng_ov:document.getElementById('eng_ov').checked?1:0,
spd_val:document.getElementById('spd_rng').value,f_acc:document.getElementById('f_acc').checked?1:0,
f_ill:document.getElementById('f_ill').checked?1:0,f_rev:document.getElementById('f_rev').checked?1:0});
fetch('/api/set?'+p.toString());}
setInterval(updateStatus,500);updateStatus();
</script></body></html>
)rawliteral";

void setupWebServer() {
  WiFi.mode(WIFI_AP);
  WiFi.softAP(AP_SSID, AP_PASS);
  server.on("/", HTTP_GET, []() { server.send_P(200, "text/html", INDEX_HTML); });
  server.on("/api/status", HTTP_GET, []() {
    unsigned long now = millis();
    bool acc_out = truck.ign_on || truck.acc_radio_mode || cfg.force_acc || (lastIgnActiveTime > 0 && (now - lastIgnActiveTime < ACC_OFF_DELAY_MS));
    bool ill_out = (acc_out && truck.ill_on) || cfg.force_ill;
    bool rev_out = (acc_out && truck.rev_on) || cfg.force_rev;
    uint8_t hud_spd = cfg.speed_override ? cfg.test_speed_kmh : truck.speed_kmh;
    bool usb_ok = (lastUsbRxTime > 0 && (now - lastUsbRxTime < 5000));
    const char *curStr = (cfg.icl_mode == 1) ? media.title : cfg.custom_text;
    char json[512];
    snprintf(json, sizeof(json),
      "{\"ign\":%d,\"eng\":%d,\"spd\":%d,\"hud_spd\":%d,\"acc\":%d,\"ill\":%d,\"rev\":%d,"
      "\"temp\":%.1f,\"baro\":%.1f,\"ax0\":%d,\"ax1\":%d,\"ax2\":%d,\"odo\":%lu,\"ill_pct\":%d,"
      "\"can_cnt\":%lu,\"usb_ok\":%d,\"usb_cnt\":%lu,\"icl_mode\":%d,\"ctext\":\"%s\",\"icl_str\":\"%s\"}",
      truck.ign_on?1:0, truck.engine_running?1:0, truck.speed_kmh, hud_spd, acc_out?1:0, ill_out?1:0, rev_out?1:0,
      truck.ambient_temp_c, truck.baro_kpa, truck.axle_weight_kg[0], truck.axle_weight_kg[1], truck.axle_weight_kg[2],
      (unsigned long)(truck.total_distance_m/1000UL), truck.ill_percent, (unsigned long)truck.can_rx_count,
      usb_ok?1:0, (unsigned long)usbCmdRxCount, cfg.icl_mode, cfg.custom_text, curStr);
    server.send(200, "application/json", json);
  });
  server.on("/api/set", HTTP_GET, []() {
    bool needSave = false;
    if (server.hasArg("icl_mode")) { cfg.icl_mode = (uint8_t)server.arg("icl_mode").toInt(); needSave = true; }
    if (server.hasArg("ctext")) {
      strncpy(cfg.custom_text, server.arg("ctext").c_str(), sizeof(cfg.custom_text) - 1);
      cfg.custom_text[sizeof(cfg.custom_text) - 1] = '\0'; needSave = true;
    }
    if (server.hasArg("spd_ov"))  cfg.speed_override = (server.arg("spd_ov") == "1");
    if (server.hasArg("eng_ov"))  cfg.test_engine_on = (server.arg("eng_ov") == "1");
    if (server.hasArg("spd_val")) cfg.test_speed_kmh = (uint8_t)server.arg("spd_val").toInt();
    if (server.hasArg("f_acc"))   cfg.force_acc = (server.arg("f_acc") == "1");
    if (server.hasArg("f_ill"))   cfg.force_ill = (server.arg("f_ill") == "1");
    if (server.hasArg("f_rev"))   cfg.force_rev = (server.arg("f_rev") == "1");
    if (needSave) saveSettings();
    server.send(200, "text/plain", "OK");
  });
  server.begin();
}

void setup() {
  Serial.begin(115200);
  Serial.setTimeout(10);
  Serial2.begin(38400, SERIAL_8N1, 16, 17);
  delay(200);
  loadSettings();
  pinMode(PIN_OUT_ACC, OUTPUT); pinMode(PIN_OUT_ILL, OUTPUT); pinMode(PIN_OUT_REV, OUTPUT);
  digitalWrite(PIN_OUT_ACC, LOW); digitalWrite(PIN_OUT_ILL, LOW); digitalWrite(PIN_OUT_REV, LOW);
  SPI.begin(SPI_SCK_PIN, SPI_MISO_PIN, SPI_MOSI_PIN, MCP_CS_PIN);
  mcp2515 = new MCP2515(MCP_CS_PIN);
  mcp2515->reset();
  mcp2515->setBitrate(CAN_500KBPS, MCP_8MHZ);
  mcp2515->setNormalMode();
  twai_general_config_t g_config = TWAI_GENERAL_CONFIG_DEFAULT(TWAI_TX_PIN, TWAI_RX_PIN, TWAI_MODE_NORMAL);
  twai_timing_config_t t_config = TWAI_TIMING_CONFIG_500KBITS();
  twai_filter_config_t f_config = TWAI_FILTER_CONFIG_ACCEPT_ALL();
  if (twai_driver_install(&g_config, &t_config, &f_config) == ESP_OK) twai_start();
  setupWebServer();
}

void loop() {
  unsigned long now = millis();
  server.handleClient();
  if (mcp2515 != nullptr) {
    while (mcp2515->readMessage(&canMsgScania) == MCP2515::ERROR_OK) parseScaniaCAN(canMsgScania);
  }
  if (truck.ign_on && !prevIgnOn) ignTurnedOnTime = now;
  prevIgnOn = truck.ign_on;
  bool acc_active = truck.ign_on || truck.acc_radio_mode || cfg.force_acc || (lastIgnActiveTime > 0 && (now - lastIgnActiveTime < ACC_OFF_DELAY_MS));
  bool ill_active = (acc_active && truck.ill_on) || cfg.force_ill;
  bool rev_active = (acc_active && truck.rev_on) || cfg.force_rev;
  digitalWrite(PIN_OUT_ACC, acc_active ? HIGH : LOW);
  digitalWrite(PIN_OUT_ILL, ill_active ? HIGH : LOW);
  digitalWrite(PIN_OUT_REV, rev_active ? HIGH : LOW);
  handleRadioUart();
  if (now - lastUartTxTime >= 500) { lastUartTxTime = now; updateUartRadioTelemetry(ill_active, rev_active); }
  processAus4Emulation(now);
  handleEOBD();
  handleUsbBridge(now, acc_active, ill_active, rev_active);
}

