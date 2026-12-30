export const directDayjsTzRestriction = {
  selector: 'CallExpression[callee.object.name="dayjs"][callee.property.name="tz"][arguments.length=2]',
  message: '壁時計は parseWallClockInTz、瞬間は dayjs(value).tz(tz) を使用してください。',
}
