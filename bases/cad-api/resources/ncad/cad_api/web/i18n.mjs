export const locale = 'en-GB';

export function t(message, params) {
  return params ? message.replace(/\{(\w+)\}/g, (match, key) => Object.hasOwn(params, key) ? params[key] : match) : message;
}
