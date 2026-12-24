// Standard ISO/IEC 15417 Code 128B encoding table (values 0..106).
// Each pattern is alternating bar/space widths (1..4 modules); codes 0..105 have 6 digits (11 modules), Stop (106) has 7 digits (13 modules).
const CODE128_PATTERNS: readonly string[] = [
  '212222', '222122', '222221', '121223', '121322', '131222', '122213', '122312', '132212', '221213',
  '221312', '231212', '112232', '122132', '122231', '113222', '123122', '123221', '223211', '221132',
  '221231', '213212', '223112', '312131', '311222', '321122', '321221', '312212', '322112', '322211',
  '212123', '212321', '232121', '111323', '131123', '131321', '112313', '132113', '132311', '211313',
  '231113', '231311', '112133', '112331', '132131', '113123', '113321', '133121', '313121', '211331',
  '231131', '213113', '213311', '213131', '311123', '311321', '331121', '312113', '312311', '332111',
  '314111', '221411', '431111', '111224', '111422', '121124', '121421', '141122', '141221', '112214',
  '112412', '122114', '122411', '142112', '142211', '241211', '221114', '413111', '241112', '134111',
  '111242', '121142', '121241', '114212', '124112', '124211', '411212', '421112', '421211', '212141',
  '214121', '412121', '111143', '111341', '131141', '114113', '114311', '411113', '411311', '113141',
  '114131', '311141', '411131', '211412', '211214', '211232', '2331112',
]

const START_B = 104
const STOP = 106
const QUIET_ZONE_MODULES = 10

export interface BarcodeRect {
  x: number
  width: number
}

export interface BarcodeLayout {
  text: string
  totalModules: number
  bars: BarcodeRect[]
}

/**
 * Encodes printable ASCII text (char codes 32..126) into an ISO/IEC 15417 Code 128B bar layout.
 */
export function encodeCode128B(rawText: string): BarcodeLayout {
  const text = rawText.trim()
  if (!text) {
    throw new Error('条码内容不能为空')
  }
  const codes: number[] = [START_B]
  let checksum = START_B
  for (let i = 0; i < text.length; i++) {
    const charCode = text.charCodeAt(i)
    if (charCode < 32 || charCode > 126) {
      throw new Error(`Code 128B 仅支持标准可见 ASCII 运单号字符（不支持 "${text[i]}"）`)
    }
    const val = charCode - 32
    codes.push(val)
    checksum += val * (i + 1)
  }
  codes.push(checksum % 103)
  codes.push(STOP)

  const bars: BarcodeRect[] = []
  let x = QUIET_ZONE_MODULES
  for (const code of codes) {
    const pattern = CODE128_PATTERNS[code]
    for (let j = 0; j < pattern.length; j++) {
      const width = pattern.charCodeAt(j) - 48
      if (j % 2 === 0) {
        bars.push({ x, width })
      }
      x += width
    }
  }
  return {
    text,
    totalModules: x + QUIET_ZONE_MODULES,
    bars,
  }
}
