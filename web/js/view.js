// Only constant artwork is rendered as SVG markup. All participant text is inserted with textContent.
const shapes = {
  chat: 'M20.8 11.6c0 4.7-4 8.4-9 8.4-1.4 0-2.6-.2-3.8-.7L3.2 21l1.3-4.6A8.2 8.2 0 0 1 3 11.6C3 7 7 3.3 12 3.3s8.8 3.7 8.8 8.3ZM8 11.7h.2m3.8 0h.2m3.8 0h.2',
  users: 'M14.5 20v-1a6 6 0 0 0-6-6h-.3a6 6 0 0 0-6 6v1M12 7.1a3.7 3.7 0 1 1-7.4 0 3.7 3.7 0 0 1 7.4 0Zm3-3.4a3.7 3.7 0 0 1 0 7.1m2 2.6a6 6 0 0 1 4.5 5.8v.8',
  settings:'m9.3 3 .7-1h4l.8 2.6 2.1 1.2 2.7-.5 2 3.4-1.9 2.1v2.4l1.9 2.1-2 3.4-2.7-.5-2.1 1.2L14 22h-4l-.8-2.6-2.1-1.2-2.7.5-2-3.4 1.9-2.1v-2.4L2.4 8.7l2-3.4 2.7.5 2.1-1.2L9.3 3ZM15.5 12a3.5 3.5 0 1 1-7 0 3.5 3.5 0 1 1 7 0Z',
  search:'M17 10.6a6.8 6.8 0 1 1-13.6 0 6.8 6.8 0 0 1 13.6 0ZM15.2 15.3 21 21',
  plus:'M5 12h14M12 5v14', back:'M15 5l-7 7 7 7', more:'M5 12h.2m6.8 0h.2m6.8 0h.2',
  close:'m6 6 12 12M6 18 18 6', next:'m9 6 6 6-6 6', down:'m6 9 6 6 6-6',
  moon:'M20.8 14a9 9 0 0 1-11-11 9.1 9.1 0 1 0 11 11Z',
  sun:'M17 12a5 5 0 1 1-10 0 5 5 0 1 1 10 0ZM12 2v2m0 16v2M2 12h2m16 0h2M5 5l1 1m12 12 1 1M5 19l1-1M18 6l1-1',
  eye:'M2 12q10-15 20 0-10 15-20 0ZM15 12a3 3 0 1 0-6 0 3 3 0 0 0 6 0Z',
  hide:'M3 3l18 18M9 5.5q7-2 13 6.5l-3.1 3.6M5.3 7.5 2 12q6 8.3 13 6.5M9 10q-1 5 5 5',
  smile:'M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0ZM8.7 10h.2m6.2 0h.2M8.6 14.4q3.4 4 6.8 0',
  quote:'M10 7H4v6h5q0 3-3 5m14-11h-6v6h5q0 3-3 5',
  expand:'M4 9V4h5m6 0h5v5m0 6v5h-5m-6 0H4v-5', history:'M3 11a9 9 0 1 1 1.8 6M3 5v6h6m3-4v5l3.5 2',
  pin:'m14 3 7 7-4 1-4 5-1 4-8-8 4-1 5-4 1-4ZM8 16l-5 5',
  mute:'M3 3l18 18M6 7Q5 9 5 13l-2 4h14M10 21h4M10 4q9-2 9 9',
  copy:'M10 8h9q2 0 2 2v9q0 2-2 2h-9q-2 0-2-2v-9q0-2 2-2ZM4 16H3V3h13v1',
  add:'M14 19a6 6 0 0 0-12 0M12 8a4 4 0 1 0-8 0 4 4 0 1 0 8 0ZM18 8v8m-4-4h8',
  logout:'M11 3H4v18h7m-1-9h11m-5-5 5 5-5 5', check:'m4 12 5 5L20 6',
  write:'m4 16 13-13 4 4L8 20l-5 1 1-5Zm10-9 4 4', bell:'M3 17h18l-2-4V9a7 7 0 0 0-14 0v4ZM10 21h4'
};
export function el(tag, cls = '', text) {
  const n = document.createElement(tag);
  n.className = cls;
  if (text != null) n.textContent = text;
  return n;
}
export function icon(name) {
  const n = el('span', 'glyph');
  n.setAttribute('aria-hidden', 'true');
  n.innerHTML = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="${name==='more'?3.6:1.75}" stroke-linecap="round" stroke-linejoin="round"><path d="${shapes[name]}"/></svg>`;
  return n;
}
export function button(label, action, symbol, cls = '') {
  const b = el('button', cls);
  b.type = 'button';
  if (symbol) b.append(icon(symbol));
  if (label) b.append(document.createTextNode(label));
  b.addEventListener('click', action);
  return b;
}
export function iconButton(label, action, symbol) {
  const b = button('', action, symbol, 'icon');
  b.title = label;
  b.setAttribute('aria-label',label);
  return b;
}

const pictures = [
  ['#f8cb72','#ed8241','<path fill="#f6a143" d="M7 31 11 7l16 12h12L53 7l4 24Z"/><path fill="#fffbea" d="M5 26q29-20 54 2v35H5Z"/><path fill="#ffb85a" d="M11 25Q17 14 34 17l-4 14Z"/><ellipse cx="32" cy="45" rx="4" ry="2.7" fill="#ba7160"/>'],
  ['#9ee3f9','#3992da','<circle fill="#fff9bf" cx="42" cy="17" r="9"/><path fill="#658de8" d="M0 42 22 9l22 32 10-11 12 13v22H0Z"/><path fill="white" d="m12 24 10-15 10 15-8-3-4 3-4-3Z"/><path fill="#315495" d="M-4 31q17 17 38 12t34-16v43H0Z"/><path d="M9 54h36M36 48h20" stroke="#8ddaf7" stroke-width="2"/>',0],
  ['#b3b0fc','#8384da','<path fill="#383668" d="M5 36 7 9l17 10h16L56 9l3 27v28H5Z"/><path fill="#fff" d="M19 43q13-8 26 0v21H19Z"/><path d="m27 43 5 5 5-5" fill="#e5a0b8"/>',1,'#fded86'],
  ['#ffcfde','#ffa9b5','<ellipse cx="21" cy="19" rx="8" ry="19" fill="#fffbec"/><ellipse cx="43" cy="19" rx="8" ry="19" fill="#fffbec"/><path d="M9 63C-3 9 67 9 55 63Z" fill="#fffbec"/><path d="M29 44h6l-3 4Z" fill="#ce7a81"/>'],
  ['#97dcbe','#42ab84','<path d="M0 33Q15 19 44 44T68 30V68H0Z" fill="#28785e"/><g fill="#fff8dc"><ellipse cx="32" cy="18" rx="8" ry="14"/><ellipse cx="18" cy="31" rx="14" ry="8"/><ellipse cx="45" cy="31" rx="14" ry="8"/><ellipse cx="24" cy="44" rx="8" ry="13" transform="rotate(24 24 44)"/><ellipse cx="41" cy="44" rx="8" ry="13" transform="rotate(-24 41 44)"/></g><circle fill="#ffbf3e" cx="32" cy="31" r="10"/>',0],
  ['#77d7ff','#346aec','<path fill="#fcfcff" d="M5 48Q3 12 36 20L48 8l1 15Q61 27 59 48v21H5Z"/><path d="M21 47q11-7 22 0-11 13-22 0Z" fill="#f6aa32"/>'],
  ['#b4e7db','#488f95','<circle cx="15" cy="20" r="10" fill="#332835"/><circle cx="49" cy="20" r="10" fill="#332835"/><ellipse cx="32" cy="40" rx="28" ry="26" fill="#fffaef"/><g fill="#332835"><ellipse cx="21" cy="37" rx="8" ry="10"/><ellipse cx="43" cy="37" rx="8" ry="10"/><ellipse cx="32" cy="46" rx="4" ry="3"/></g>',1,'#fff'],
  ['#ffd491','#f5938e','<circle fill="#fffae2" cx="24" cy="25" r="13"/><path fill="#eb8271" d="M0 39q20-12 37-3t27-4v35H0Z"/><path fill="#8c5789" d="M-3 36q28 27 67-4v32H0Z"/><path stroke="#ffeac9" d="M9 47h21m-8 4h12M4 44h15"/>',0],
  ['#fbd875','#f89155','<g fill="#9d593d"><circle cx="13" cy="20" r="10"/><circle cx="51" cy="20" r="10"/><ellipse cx="32" cy="41" rx="27" ry="28"/></g><ellipse cx="32" cy="47" rx="12" ry="10" fill="#ffdca3"/><path d="M27 44h10l-5 5Z" fill="#402820"/>'],
  ['#92c2fc','#5664af','<path fill="#304a91" d="M0 28q26 9 64 1v35H0Z"/><path fill="#fffcf0" d="M31 7 12 38h19Zm3 8v23h15Z"/><path fill="#ffad63" d="M9 40h44l-8 8H16Z"/><path stroke="#99dcff" d="M6 52h27m-7 5h25"/>',0],
  ['#d2e7a8','#8fcb86','<g fill="#43925b"><circle cx="16" cy="28" r="11"/><circle cx="48" cy="28" r="11"/><ellipse cx="32" cy="46" rx="28" ry="24"/></g><path stroke="#fff4c0" stroke-width="2" fill="none" d="M26 45q6 6 12 0"/>'],
  ['#6781cc','#363466','<path d="M42 10a17 17 0 1 0 10 25A18 18 0 0 1 42 10" fill="#fff5be"/><g fill="#fff6dd"><circle cx="13" cy="15" r="1.5"/><circle cx="49" cy="12" r="2"/><circle cx="11" cy="35" r="2"/></g><path fill="#242852" d="m0 43 12 8 6-6 11 7 14-10 21 9v13H0Z"/>',0]
];
export const avatarCount = pictures.length;
let sequence = 0;
export function avatar(person = {}, size = '', group = false) {
  const n = el('span', 'avatar ' + size + (group ? ' groupAvatar' : ''));
  const seed = String(person.qqId ?? person.peerId ?? person.groupId ?? '0');
  const hash = [...seed].reduce((a,b) => (31*a+b.charCodeAt(0))>>>0, 0);
  const preset = /^preset:(\d+)$/.exec(person.avatarUrl || '');
  const index = (preset ? Number(preset[1]) : hash) % pictures.length;
  const [a,b,body,face=1,eye='#49302d'] = pictures[index] || pictures[0];
  const uid = 'av'+(++sequence);
  const art = group ? '<path fill="#fff" d="M7 49a16 16 0 0 1 32 0ZM34 34q20-10 23 14H42q-1-8-8-14"/><circle cx="23" cy="21" r="10" fill="#fff"/><circle cx="44" cy="23" r="8" fill="#fff"/>' :
    body + (face ? `<g fill="${eye}"><ellipse cx="21" cy="37" rx="2.2" ry="3"/><ellipse cx="43" cy="37" rx="2.2" ry="3"/></g><g fill="#ff9090" opacity=".6"><ellipse cx="14" cy="43" rx="4" ry="2.2"/><ellipse cx="50" cy="43" rx="4" ry="2.2"/></g>` : '');
  n.innerHTML = `<svg viewBox="0 0 64 64" aria-hidden="true"><defs><linearGradient id="${uid}" x2=".55" y2="1"><stop stop-color="${a}"/><stop offset="1" stop-color="${b}"/></linearGradient></defs><rect width="64" height="64" fill="url(#${uid})"/>${art}</svg>`;
  return n;
}
export function time(ms, full = false) {
  if (!ms) return '';
  const d = new Date(ms), now = new Date();
  const hm = [d.getHours(),d.getMinutes()].map(v => String(v).padStart(2,'0')).join(':');
  if (d.toDateString() === now.toDateString()) return hm;
  now.setDate(now.getDate()-1);
  const day = d.toDateString() === now.toDateString() ? '昨天' :
    (d.getFullYear() === new Date().getFullYear() ? '' : d.getFullYear()+'/')+(d.getMonth()+1)+'/'+d.getDate();
  return full ? day+' '+hm : day;
}
