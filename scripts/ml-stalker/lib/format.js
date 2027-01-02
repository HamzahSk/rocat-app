'use strict';
/*
 * Format teks hasil stalk (diadaptasi dari plugins/tools/mlstalk.js
 * roccky_bot, tanpa markup WhatsApp). Hanya field yang benar-benar
 * ada di parser lib/mlbb.js yang ditampilkan; field kosong/0 yang
 * tidak bermakna disembunyikan, bukan dikarang.
 */

function clean(value, max) {
  return String(value == null ? '' : value)
    .replace(/[\u0000-\u001f\u007f]/g, ' ').replace(/\s+/g, ' ').trim()
    .slice(0, max || 80);
}
function num(value) {
  var n = Number(value);
  return Number.isFinite(n) ? n.toLocaleString('id-ID') : '-';
}
function pct(value) {
  var n = Number(value);
  return Number.isFinite(n) ? n.toFixed(2).replace('.', ',') + '%' : '-';
}
function dateText(value) {
  var date = value ? new Date(value) : null;
  if (!date || isNaN(date.getTime())) return null;
  try {
    return new Intl.DateTimeFormat('id-ID', {
      dateStyle: 'medium', timeStyle: 'short'
    }).format(date);
  } catch (e) { return date.toISOString(); }
}

var RELATION_LABEL = { partner: 'Pasangan', besties: 'Besties', confidant: 'Confidant' };

function formatProfile(result) {
  var p = result.profile || {};
  var title = [p.nameDisplay && p.nameDisplay.title,
    p.nameDisplay && p.nameDisplay.tag ? '[' + p.nameDisplay.tag + ']' : null]
    .filter(Boolean).join(' ');
  var location = (p.location || []).concat(
    p.countryCode ? [String(p.countryCode).toUpperCase()] : []).filter(Boolean).join(', ');
  var qualities = (p.collection && p.collection.qualities) || {};
  var qualityText = [
    ['common', 'Common'], ['exceptional', 'Exceptional'], ['deluxe', 'Deluxe'],
    ['exquisite', 'Exquisite'], ['grand', 'Grand'], ['legend', 'Legend']
  ].filter(function (pair) { return qualities[pair[0]]; })
    .map(function (pair) { return pair[1] + ' ' + num(qualities[pair[0]]); }).join(' • ');
  var rankStars = p.rank && p.rank.stars != null ? ' ★' + p.rank.stars : '';
  var collection = p.collection ? {
    tier: p.collection.tier || p.collection.level,
    level: p.collection.allTypeLevel || p.collection.level,
    points: p.collection.allTypePoints || p.collection.points,
    nextLevelPoints: p.collection.nextLevelPoints
  } : null;
  var signature = p.signature || p.sign;
  var lines = [
    'ML Stalker — Profil',
    'Nama: ' + (clean(p.name) || 'Tidak diketahui') + (p.certified ? ' ✅' : '') +
      (title ? ' — ' + clean(title, 100) : ''),
    'ID: ' + result.roleId + ' (' + result.zoneId + ')' +
      (p.level ? ' | Level ' + num(p.level) : ''),
    p.teamName ? 'Tim: ' + clean(p.teamName) +
      (p.teamSimpleName ? ' [' + clean(p.teamSimpleName, 40) + ']' : '') : null,
    'Rank: ' + (clean(p.rank && p.rank.fullName, 60) || '-') + rankStars +
      ' | Poin ' + num(p.rankPoints) +
      (p.highestRankPoints ? ' (tertinggi ' + num(p.highestRankPoints) + ')' : ''),
    p.historyRankLevel ? 'Rank tertinggi (level): ' + num(p.historyRankLevel) : null,
    'Credit score: ' + num(p.creditScore) +
      (location ? ' | Lokasi: ' + clean(location, 100) : ''),
    signature ? 'Signature: ' + clean(signature, 160) : null,
    'Match: ' + num(p.totalMatches) + ' | Like ' + num(p.likes) +
      ' (battle ' + num(p.battleLikes) + ')',
    'Sosial: ' + num(p.followers) + ' followers • ' + num(p.following) +
      ' following • ' + num(p.watcherNum) + ' penonton',
    'Koleksi: ' + num(p.heroCount) + ' hero • ' + num(p.skinCount) + ' skin',
    collection && collection.level ? 'Kolektor: ' + collection.tier +
      ' (level ' + num(collection.level) + ') | ' + num(collection.points) +
      (collection.nextLevelPoints ? '/' + num(collection.nextLevelPoints) : '') + ' poin' : null,
    qualityText ? 'Kualitas skin: ' + qualityText : null,
    p.achievementScore ? 'Skor achievement: ' + num(p.achievementScore) : null,
    dateText(p.lastLoginAt) ? 'Terakhir login: ' + dateText(p.lastLoginAt) : null
  ];
  (p.affinity || []).forEach(function (item) {
    lines.push((RELATION_LABEL[item.relation] || 'Afinitas') + ': ' +
      (clean(item.name) || '-') + ' (' + clean(item.roleId, 30) +
      (item.zoneId ? ' (' + item.zoneId + ')' : '') + ')');
  });
  if (result.errors && result.errors.stats) {
    lines.push('Catatan: statistik tidak dapat diambil: ' +
      clean(result.errors.stats.message, 160));
  }
  return lines.filter(Boolean).join('\n');
}

function formatStats(result) {
  var s = result.stats;
  if (!s) {
    return 'Statistik MLBB tidak tersedia' +
      (result.errors && result.errors.stats
        ? ': ' + clean(result.errors.stats.message, 160) : '.');
  }
  var modes = Object.entries(s.byType || {})
    .sort(function (a, b) { return b[1].matches - a[1].matches; }).slice(0, 6)
    .map(function (entry) {
      var mode = entry[1];
      return 'Mode ' + entry[0] + ': ' + num(mode.matches) + ' match • WR ' +
        pct(mode.winRate) + ' • MVP ' + num(mode.mvp) + ' • KDA ' +
        Number((mode.avg && mode.avg.kda) || 0).toFixed(2).replace('.', ',');
    });
  var kills = s.kills || {};
  var avg = s.avg || {};
  return [
    'ML Stalker — Statistik',
    'Nama: ' + (clean(s.name || (result.profile && result.profile.name)) || '-') +
      ' (' + result.roleId + ' (' + result.zoneId + '))',
    'Match: ' + num(s.totalMatches) + ' | Menang ' + num(s.wins) +
      ' | Kalah ' + num(s.losses) + ' | WR ' + pct(s.winRate),
    'MVP: ' + num(s.mvp) + ' (kalah MVP ' + num(s.loseMvp) +
      ') | Reputasi ' + num(s.reputation),
    'KDA rata-rata: ' + Number(avg.kda || 0).toFixed(2).replace('.', ',') +
      ' | Join ' + pct(avg.join),
    'Damage: ' + num(avg.damage) + ' | Gold ' + num(avg.money) +
      ' | Tower ' + num(avg.tower),
    s.popularity ? 'Charisma: ' + num(s.popularity) +
      ' | Dukungan: ' + num(s.beSupport) : null,
    'Multi kill: Double ' + num(kills.double) + ' • Triple ' + num(kills.triple) +
      ' • Quadra ' + num(kills.quadra) + ' • Penta ' + num(kills.penta)
  ].concat(modes).filter(Boolean).join('\n');
}

function formatHeroes(result) {
  var heroes = ((result.stats && result.stats.heroes) || []).slice()
    .sort(function (a, b) { return b.matches - a.matches; }).slice(0, 10);
  if (!heroes.length) return 'Daftar hero MLBB tidak tersedia untuk pemain ini.';
  var name = clean((result.profile && result.profile.name) ||
    (result.stats && result.stats.name));
  var lines = ['Hero teratas' + (name ? ' ' + name : '')];
  heroes.forEach(function (hero, index) {
    lines.push((index + 1) + '. Hero #' + hero.heroId + ' — ' + num(hero.matches) +
      ' match • WR ' + pct(hero.winRate) + ' (' + num(hero.wins) + ' menang)');
  });
  return lines.join('\n');
}

function formatMatches(result) {
  var matches = (result.stats && result.stats.matches) || [];
  if (!matches.length) return 'Match terakhir MLBB tidak tersedia untuk pemain ini.';
  var name = clean((result.profile && result.profile.name) ||
    (result.stats && result.stats.name));
  var lines = ['Match terakhir' + (name ? ' ' + name : '')];
  matches.slice(0, 10).forEach(function (match, index) {
    var when = match.time ? dateText(match.time * 1000) : null;
    var duration = match.duration
      ? Math.floor(match.duration / 60) + 'm ' + (match.duration % 60) + 's' : '-';
    var d = match.detail || {};
    lines.push((index + 1) + '. ' + (match.win ? 'Menang' : 'Kalah') +
      ' • Hero #' + (d.heroId || '-') + ' • KDA ' + num(d.kills) + '/' +
      num(d.deaths) + '/' + num(d.assists) + ' • ' + duration +
      (when ? ' • ' + when : ''));
  });
  return lines.join('\n');
}

module.exports = {
  formatProfile: formatProfile,
  formatStats: formatStats,
  formatHeroes: formatHeroes,
  formatMatches: formatMatches
};
