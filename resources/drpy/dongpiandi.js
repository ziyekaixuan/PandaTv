// Panda DRPY 单站示例：懂片帝（仅官方线路）。
// 接口路径与 HMAC-SHA256 签名方式参考 https://github.com/qist/tvbox/blob/master/py/懂片帝.py
var rule = {
  title: '懂片帝',
  host: 'https://dongpian9.com',
  headers: {
    'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36',
    'Accept': 'application/json',
    'Accept-Language': 'zh-CN,zh;q=0.9',
  },
  class_name: '电影&电视剧&动漫&综艺&短剧',
  class_url: 'movie&series&anime&variety&short_drama',
  homeUrl: '/v1/browse/catalog?kind=movie&page=1&limit=24',
  url: '/v1/browse/catalog?kind=fyclass&page=fypage&limit=24',
  searchUrl: '/v1/browse/catalog?q=**&page=fypage&limit=24',
  推荐: dpdCatalog,
  一级: dpdCatalog,
  搜索: dpdCatalog,

  二级: async function(input, ctx) {
    var vid = String(ctx.id || input || '').trim();
    if (!vid) throw Error('懂片帝影片标识无效');
    var encodedId = encodeURIComponent(vid);
    var detail = await dpdSignedJson(ctx, 'GET', '/v1/catalog/' + encodedId + '/detail');
    if (!detail) throw Error('懂片帝未返回影片详情');
    var episodes = await dpdEpisodes(ctx, encodedId);
    var playUrls = [];
    for (var i = 0; i < episodes.length; i++) {
      var ep = episodes[i];
      var token = String(ep.token || ep.id || '').trim();
      if (!token) continue;
      var label = dpdClean(ep.title || ep.display_name || ep.key || ('第' + (i + 1) + '集'));
      playUrls.push(label + '$' + token);
    }
    var kind = String(detail.content_kind || '');
    var genres = Array.isArray(detail.genres) ? detail.genres : [];
    var actors = Array.isArray(detail.actors) ? detail.actors.slice(0, 8).filter(Boolean) : [];
    var directors = Array.isArray(detail.directors) ? detail.directors.filter(Boolean) : [];
    return {
      vod_id: vid,
      vod_name: String(detail.title || ''),
      vod_pic: String(detail.poster_url || ''),
      type_name: DPD_KIND_NAMES[kind] || (genres[0] ? String(genres[0]) : kind),
      vod_year: detail.year ? String(detail.year) : '',
      vod_area: String(detail.area || ''),
      vod_actor: actors.join(' / '),
      vod_director: directors.join(' / '),
      vod_content: String(detail.description || ''),
      vod_remarks: String(detail.remarks || detail.episode_progress_text || ''),
      vod_play_from: playUrls.length ? '懂片帝官方' : '',
      vod_play_url: playUrls.join('#'),
    };
  },

  lazy: async function(input, ctx) {
    var token = String(input || '').trim();
    if (!token) throw Error('懂片帝播放标识无效');
    var data = await dpdSignedJson(ctx, 'GET', '/v1/playback/resolve/' + encodeURIComponent(token) + '?view=compact');
    var options = Array.isArray(data && data.line_options) ? data.line_options : [];
    var officials = options.filter(dpdIsOfficial).sort(function(left, right) {
      var sel = (right.selected ? 1 : 0) - (left.selected ? 1 : 0);
      if (sel !== 0) return sel;
      var prio = (right.default_priority ? 1 : 0) - (left.default_priority ? 1 : 0);
      if (prio !== 0) return prio;
      return (Number(right.preference_weight) || 0) - (Number(left.preference_weight) || 0);
    });
    if (!officials.length) throw Error('懂片帝暂无可用的官方线路');
    var baseHeader = {
      'User-Agent': (ctx.headers && ctx.headers['User-Agent']) || rule.headers['User-Agent'],
      'Referer': dpdHost(ctx) + '/',
    };
    var lastError = null;
    for (var i = 0; i < officials.length; i++) {
      var option = officials[i];
      var directUrl = String(option.url || '').trim();
      if (option.resolved && /^https?:\/\//i.test(directUrl)) {
        var directType = dpdMediaType(directUrl, option.url_kind);
        if (directType) {
          return {
            parse: 0,
            url: directUrl,
            type: directType,
            header: dpdMediaHeaders(baseHeader, option.headers || option.header),
          };
        }
      }
      var ticket = dpdTicket(option);
      if (!ticket) continue;
      var resolved;
      try {
        resolved = await dpdResolveLine(ctx, ticket);
      } catch (err) {
        lastError = err;
        continue;
      }
      var line = resolved && resolved.line;
      var mediaUrl = String((line && line.url) || '').trim();
      if (!/^https?:\/\//i.test(mediaUrl)) continue;
      return {
        parse: 0,
        url: mediaUrl,
        type: dpdMediaType(mediaUrl, line.url_kind) || 'mp4',
        header: dpdMediaHeaders(baseHeader, line.headers || line.header),
      };
    }
    throw lastError || Error('懂片帝官方线路暂时不可用');
  },
};

var DPD_SIGN_KEY = '8b9a908a05eac640e1ee06f52acaa741bfe4ba9e004eeffdbeb635e532e06666';
var dpdSessionCookie = '';
var DPD_KIND_NAMES = {
  movie: '电影',
  series: '电视剧',
  anime: '动漫',
  variety: '综艺',
  short_drama: '短剧',
};

function dpdHost(ctx) {
  return String((ctx && ctx.host) || rule.host).replace(/\/+$/, '');
}

function dpdHostName(host) {
  return host.replace(/^https?:\/\//i, '').replace(/\/.*$/, '');
}

function dpdFullPath(input, host) {
  var raw = String(input || '');
  if (raw.startsWith(host + '/')) return raw.slice(host.length);
  var match = raw.match(/^https?:\/\/[^/]+(\/.*)$/i);
  if (match) return match[1];
  return raw.startsWith('/') ? raw : '/' + raw;
}

function dpdNonce() {
  var hex = '0123456789abcdef';
  var out = '';
  for (var i = 0; i < 32; i++) out += hex.charAt(Math.floor(Math.random() * 16));
  return out;
}

function dpdClean(value) {
  return String(value || '').replace(/[$#]/g, ' ').trim();
}

function dpdIsOfficial(option) {
  if (!option || typeof option !== 'object') return false;
  if (option.resolve_mode === 'parse' || option.default_priority === true) return true;
  var text = String(option.label || '') + ' ' + String(option.display_label || '') + ' ' + String(option.provider_name || '');
  return /官方/.test(text);
}

function dpdTicket(option) {
  var ticket = String(option.resolve_ticket || '').trim();
  if (ticket) return ticket;
  var rawUrl = String(option.url || '').trim();
  if (rawUrl.startsWith('resolve://')) return rawUrl.slice(10).trim();
  if (option.url_kind === 'resolve_ticket') return rawUrl;
  return '';
}

function dpdMediaType(url, kind) {
  var lowerKind = String(kind || '').toLowerCase();
  if (lowerKind === 'm3u8' || lowerKind === 'hls') return 'hls';
  if (lowerKind === 'mp4') return 'mp4';
  var path = String(url || '').split(/[?#]/)[0].toLowerCase();
  if (path.endsWith('.m3u8')) return 'hls';
  if (path.endsWith('.mp4')) return 'mp4';
  return '';
}

function dpdMediaHeaders(base, extra) {
  var merged = {};
  var key;
  for (key in base) {
    if (Object.prototype.hasOwnProperty.call(base, key) && base[key]) merged[key] = base[key];
  }
  if (extra && typeof extra === 'object') {
    for (key in extra) {
      if (Object.prototype.hasOwnProperty.call(extra, key) && extra[key]) merged[key] = String(extra[key]);
    }
  }
  return merged;
}

async function dpdSignedRequest(ctx, method, fullPath, body, extraHeaders) {
  var host = dpdHost(ctx);
  var verb = String(method || 'GET').toUpperCase();
  var payload = body === undefined ? undefined : JSON.stringify(body);
  var ts = String(Date.now());
  var nonce = dpdNonce();
  var message = verb + '\n' + fullPath + '\n' + ts + '\n' + nonce;
  var signature = CryptoJS.HmacSHA256(message, DPD_SIGN_KEY).toString(CryptoJS.enc.Hex);
  var headers = {
    'User-Agent': (ctx && ctx.headers && ctx.headers['User-Agent']) || rule.headers['User-Agent'],
    'Accept': 'application/json',
    'Accept-Language': 'zh-CN,zh;q=0.9',
    'Origin': host,
    'Referer': host + '/',
    'X-AI-Movie-Site-Host': dpdHostName(host),
    'x-ai-movie-timestamp': ts,
    'x-ai-movie-nonce': nonce,
    'x-ai-movie-signature': signature,
  };
  if (extraHeaders && typeof extraHeaders === 'object') {
    for (var key in extraHeaders) {
      if (Object.prototype.hasOwnProperty.call(extraHeaders, key) && extraHeaders[key]) {
        headers[key] = String(extraHeaders[key]);
      }
    }
  }
  var options = { method: verb, headers: headers };
  if (payload !== undefined) {
    headers['Content-Type'] = 'application/json';
    options.body = payload;
  }
  return req(host + fullPath, options);
}

function dpdExtractCookies(response) {
  var headers = (response && response.headers) || {};
  var headerKey = Object.keys(headers).find(function(key) { return key.toLowerCase() === 'set-cookie'; });
  var raw = headerKey ? headers[headerKey] : '';
  var text = Array.isArray(raw) ? raw.join('\n') : String(raw || '');
  var jar = {};
  text.replace(/(?:^|[\n,;]\s*)([!#$%&'*+.^_`|~\w-]+)=([^;,\r\n]*)/g, function(_, name, value) {
    if (/^(expires|max-age|domain|path|samesite|priority|version)$/i.test(name)) return _;
    var trimmed = String(value || '').trim();
    if (trimmed) jar[name] = trimmed;
    return _;
  });
  return Object.keys(jar).map(function(name) { return name + '=' + jar[name]; }).join('; ');
}

async function dpdEnsureSession(ctx, forceRefresh) {
  if (dpdSessionCookie && !forceRefresh) return dpdSessionCookie;
  var response = await dpdSignedRequest(ctx, 'POST', '/v1/users/anonymous', { anonymous_id: 'anon_' + dpdNonce().slice(0, 24) });
  if (!response || response.code < 200 || response.code >= 300) {
    throw Error('懂片帝访客会话获取失败（HTTP ' + (response ? response.code : 0) + '）');
  }
  var cookie = dpdExtractCookies(response);
  if (!cookie) throw Error('懂片帝未返回访客会话');
  dpdSessionCookie = cookie;
  return dpdSessionCookie;
}

async function dpdResolveLine(ctx, ticket) {
  var cookie = dpdSessionCookie;
  for (var attempt = 0; attempt < 2; attempt++) {
    var response = await dpdSignedRequest(
      ctx,
      'POST',
      '/v1/playback/resolve-line?view=compact',
      { ticket: ticket },
      cookie ? { Cookie: cookie } : undefined
    );
    if (response && response.code >= 200 && response.code < 300) {
      return JSON.parse(response.content);
    }
    if (response && (response.code === 401 || response.code === 403) && attempt === 0) {
      cookie = await dpdEnsureSession(ctx, true);
      continue;
    }
    throw Error('懂片帝官方线路解析失败（HTTP ' + (response ? response.code : 0) + '）');
  }
  throw Error('懂片帝官方线路解析失败');
}

async function dpdSignedJson(ctx, method, fullPath, body) {
  var lastError = null;
  for (var attempt = 0; attempt < 2; attempt++) {
    var response = await dpdSignedRequest(ctx, method, fullPath, body);
    if (response && response.code >= 200 && response.code < 300) {
      try {
        var parsed = JSON.parse(response.content);
        if (parsed !== null && parsed !== undefined) return parsed;
      } catch (err) {
        lastError = err;
      }
    } else {
      lastError = Error('懂片帝接口请求失败（HTTP ' + (response ? response.code : 0) + '）');
    }
  }
  throw lastError || Error('懂片帝接口请求失败');
}

async function dpdCatalog(input, ctx) {
  var host = dpdHost(ctx);
  var fullPath = dpdFullPath(input, host);
  var data = await dpdSignedJson(ctx, 'GET', fullPath);
  var cards = Array.isArray(data && data.cards) ? data.cards : [];
  var list = [];
  for (var i = 0; i < cards.length; i++) {
    var card = cards[i];
    if (!card) continue;
    var vid = String(card.id || card.variant_id || '').trim();
    var name = String(card.title || card.name || '').trim();
    if (!vid || !name) continue;
    var kind = String(card.content_kind || '');
    list.push({
      vod_id: vid,
      vod_name: name,
      vod_pic: String(card.poster_url || card.poster || ''),
      vod_remarks: String(card.remarks || ''),
      vod_year: card.year ? String(card.year) : '',
      type_name: DPD_KIND_NAMES[kind] || kind,
    });
  }
  var pagination = (data && data.pagination) || {};
  var total = Number(pagination.total) || 0;
  var limit = Number(pagination.limit) || 24;
  var page = (ctx && ctx.page) || 1;
  var pagecount = page;
  if (total > 0 && limit > 0) pagecount = Math.max(page, Math.ceil(total / limit));
  else if (pagination.has_more) pagecount = page + 1;
  return { page: page, pagecount: pagecount, list: list };
}

async function dpdEpisodes(ctx, encodedId) {
  var episodes = [];
  var seen = {};
  var offset = 0;
  var limit = 48;
  for (var round = 0; round < 30; round++) {
    var path = '/v1/catalog/' + encodedId + '/episodes?limit=' + limit + '&offset=' + offset + '&fallback=default';
    var data = await dpdSignedJson(ctx, 'GET', path);
    var batch = Array.isArray(data && data.episodes) ? data.episodes : [];
    for (var i = 0; i < batch.length; i++) {
      var ep = batch[i];
      var key = String((ep && (ep.token || ep.id)) || '').trim();
      if (key && !seen[key]) {
        seen[key] = true;
        episodes.push(ep);
      }
    }
    var pagination = (data && data.episode_pagination) || {};
    if (!pagination.has_more || !batch.length) break;
    var nextOffset = pagination.next_offset !== undefined && pagination.next_offset !== null
      ? Number(pagination.next_offset)
      : offset + batch.length;
    if (!Number.isFinite(nextOffset) || nextOffset <= offset) break;
    offset = nextOffset;
  }
  return episodes;
}
