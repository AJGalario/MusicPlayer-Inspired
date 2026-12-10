/* HeadSet Widget: compact browser-app frontend for the dependency-free Java music server. */
(() => {
  'use strict';
  const $ = id => document.getElementById(id);
  const audio = $('audio');
  const ui = {
    title:$('title'), artist:$('artist'), cover:$('cover'), fallback:$('artFallback'),
    seek:$('seek'), elapsed:$('elapsed'), duration:$('duration'),
    play:$('play'), playIcon:$('playIcon'), pauseIcon:$('pauseIcon'),
    shuffle:$('shuffle'), repeat:$('repeat'), repeatOne:$('repeatOne'),
    volume:$('volume'), mute:$('mute'), volumeIcon:$('volumeIcon'), mutedIcon:$('mutedIcon'),
    library:$('libraryPanel'), settings:$('settingsPanel'), songs:$('songs'), search:$('search'),
    sort:$('sortSelect'),
    fileInput:$('fileInput'), count:$('songCount'), libraryCount:$('libraryCount'),
    empty:$('emptyList'), speed:$('speed'), speedLabel:$('speedLabel'), toast:$('toast'),
    label:$('nowLabel'), add:$('addQuick')
  };
  const settings = {
    read(name, fallback) {try {const v = localStorage.getItem('hw:' + name);return v == null ? fallback : JSON.parse(v);}catch{return fallback;}},
    write(name, value) {try{localStorage.setItem('hw:' + name, JSON.stringify(value));}catch{}}
  };
  let tracks = [], current = -1, shuffle = settings.read('shuffle',false), repeat = settings.read('repeat',0);
  let sortMode = settings.read('sort', 'name-asc');
  let playingOrder = [], seeking = false, toastTimer, currentObjectUrls = [], autoRefreshDone = false;
  let audioContext, filters = [];
  const frequencies = [60,250,1000,4000,12000];
  const presets = {flat:[0,0,0,0,0],bass:[8,5,0,-2,-3],vocal:[-3,-1,4,5,2],pop:[-1,2,4,2,-1],rock:[5,3,-1,3,5]};
  let gains = settings.read('gains',[0,0,0,0,0]);
  if(!Array.isArray(gains)||gains.length!==5) gains=[0,0,0,0,0];
  const fmt = sec => Number.isFinite(sec) ? `${Math.floor(sec/60)}:${String(Math.floor(sec%60)).padStart(2,'0')}` : '0:00';
  const paint = el => el.style.setProperty('--fill',`${100*(+el.value-(+el.min||0))/((+el.max||100)-(+el.min||0))}%`);
  const isStandalone = location.protocol === 'file:';
  const isWidgetWindow = !isStandalone && /(?:[?&])widget=1\b/.test(location.search);
  if(isWidgetWindow){
    const clampWidget = () => {
      if(window.outerWidth > 460 || window.outerHeight > 680){
        try{ window.resizeTo(420, 640); }catch{}
      }
    };
    clampWidget();
    window.addEventListener('resize', clampWidget);
  }
  const getSrc = t => t.local ? t.src : '/audio/'+encodeURIComponent(t.id);
  const getCover = t => t.coverUrl ? t.coverUrl : (!t.local && t.cover ? '/cover/'+encodeURIComponent(t.id) : null);
  function toast(s){ui.toast.textContent=s;ui.toast.classList.add('visible');clearTimeout(toastTimer);toastTimer=setTimeout(()=>ui.toast.classList.remove('visible'),2300);}
  const busy = {kind:null, token:0, shownAt:0};
  function setBusy(kind, label, ratio){
    if(busy.kind !== kind){ busy.token++; busy.shownAt = performance.now(); }
    busy.kind = kind;
    const strip = $('loadStrip');
    strip.hidden = false;
    $('loadLabel').textContent = label;
    const fill = $('loadFill');
    if(ratio == null || !Number.isFinite(ratio)){
      strip.classList.add('indeterminate');
      strip.removeAttribute('aria-valuenow');
      $('loadPct').textContent = '';
      fill.style.width = '';
    }else{
      const pct = Math.max(0, Math.min(100, Math.round(ratio * 100)));
      strip.classList.remove('indeterminate');
      strip.setAttribute('aria-valuenow', String(pct));
      fill.style.width = pct + '%';
      $('loadPct').textContent = pct + '%';
    }
  }
  function clearBusy(kind){
    if(kind && busy.kind !== kind) return;
    const token = ++busy.token;
    const kindNow = busy.kind;
    const wait = Math.max(0, 450 - (performance.now() - busy.shownAt));
    setTimeout(() => {
      if(busy.token !== token || busy.kind !== kindNow) return;
      busy.kind = null;
      const strip = $('loadStrip');
      strip.hidden = true;
      strip.classList.remove('indeterminate');
    }, wait);
  }
  function bufferRatio(){
    const d = audio.duration;
    if(!Number.isFinite(d) || d <= 0) return null;
    try{
      if(!audio.buffered || !audio.buffered.length) return 0;
      return Math.min(1, audio.buffered.end(audio.buffered.length - 1) / d);
    }catch{return null;}
  }
  function showSongLoad(label){
    if(busy.kind === 'upload' || busy.kind === 'library') return;
    setBusy('song', label, bufferRatio());
  }
  function panel(name){
    const library = name==='library', eq=name==='settings';
    ui.library.hidden=!library; ui.settings.hidden=!eq;
    $('libraryToggle').classList.toggle('active',library); $('settingsToggle').classList.toggle('active',eq);
    $('libraryToggle').setAttribute('aria-expanded',String(library)); $('settingsToggle').setAttribute('aria-expanded',String(eq));
    if(library)ui.search.focus();
    if(eq) initAudioContext();
  }
  $('libraryToggle').addEventListener('click',()=>panel(ui.library.hidden?'library':null));
  $('settingsToggle').addEventListener('click',()=>panel(ui.settings.hidden?'settings':null));
  $('queueShortcut').addEventListener('click',()=>panel('library'));
  document.querySelectorAll('[data-close]').forEach(el=>el.addEventListener('click',()=>panel(null)));
  ui.add.addEventListener('click',()=>ui.fileInput.click());
  $('uploadBtn').addEventListener('click',()=>ui.fileInput.click());
  $('emptyAdd').addEventListener('click',()=>ui.fileInput.click());
  $('refresh').addEventListener('click',()=>loadTracks(null,true));
  function rebuildOrder(){
    playingOrder=tracks.map((_,i)=>i);
    if(shuffle)for(let i=playingOrder.length-1;i>0;i--){const j=Math.floor(Math.random()*(i+1));[playingOrder[i],playingOrder[j]]=[playingOrder[j],playingOrder[i]];}
    if(current>=0){const n=playingOrder.indexOf(current);if(n>0){playingOrder.splice(n,1);playingOrder.unshift(current);}}
  }
  function updateModes(){
    ui.shuffle.classList.toggle('on',shuffle);ui.shuffle.setAttribute('aria-label',shuffle?'Shuffle on':'Shuffle off');
    ui.repeat.classList.toggle('on',repeat>0);ui.repeat.setAttribute('aria-label',`Repeat ${['off','all','one'][repeat]}`);
    ui.repeatOne.hidden=repeat!==2;
  }
  ui.shuffle.addEventListener('click',()=>{shuffle=!shuffle;settings.write('shuffle',shuffle);rebuildOrder();updateModes();toast(shuffle?'Shuffle on':'Shuffle off');});
  ui.repeat.addEventListener('click',()=>{repeat=(repeat+1)%3;settings.write('repeat',repeat);updateModes();toast(['Repeat off','Repeat all','Repeat one'][repeat]);});
  function formatArtistLine(t){
    const artist = t.artist || t.albumArtist || (t.local ? 'Local file' : 'Unknown artist');
    return t.album ? `${artist} · ${t.album}` : artist;
  }
  function syncTrackDisplay(t){
    ui.title.textContent = t.title || 'Untitled';
    ui.title.title = t.title || '';
    ui.artist.textContent = formatArtistLine(t);
    ui.artist.title = t.albumArtist && t.albumArtist !== t.artist ? `Album Artist: ${t.albumArtist}` : '';
    const cover = getCover(t);
    ui.cover.hidden = !cover;
    ui.fallback.hidden = !!cover;
    if(cover){
      if(ui.cover.getAttribute('src') !== cover){
        ui.cover.onload = () => {
          try{
            const c = document.createElement('canvas');
            c.width = c.height = 20;
            c.getContext('2d').drawImage(ui.cover, 0, 0, 20, 20);
            const d = c.getContext('2d').getImageData(10, 10, 1, 1).data;
            document.documentElement.style.setProperty('--accent', `rgb(${Math.max(130, d[0])},${Math.max(116, d[1])},${Math.max(165, d[2])})`);
          }catch{}
        };
        ui.cover.src = cover;
      }
    } else {
      ui.cover.removeAttribute('src');
      document.documentElement.style.setProperty('--accent', '#c8b6ff');
    }
    updateMedia(t);
    document.title = `${t.title || 'Untitled'} · HeadSet`;
  }
  function updateMedia(t){
    if(!('mediaSession' in navigator))return;
    try{navigator.mediaSession.metadata=new MediaMetadata({title:t.title,artist:t.artist||t.albumArtist||'Local music',album:t.album||'',artwork:getCover(t)?[{src:getCover(t)}]:[]});}catch{}
  }
  function setTrack(i,autoplay=false){
    if(i<0||i>=tracks.length)return;
    const t=tracks[i]; current=i;
    audio.src=getSrc(t);audio.load();
    ui.label.textContent='NOW PLAYING';
    syncTrackDisplay(t);
    ui.seek.value=0;paint(ui.seek);ui.elapsed.textContent='0:00';ui.duration.textContent='0:00';
    settings.write('last',t.id); renderList();
    if(autoplay) playAudio();
  }
  function playAudio(){
    initAudioContext();
    if(audioContext&&audioContext.state==='suspended')audioContext.resume().catch(()=>{});
    audio.play().catch(()=>toast('Could not play this audio file'));
  }
  function toggle(){
    if(current<0){if(!tracks.length){panel('library');return;}setTrack(0,true);return;}
    if(audio.paused)playAudio();else audio.pause();
  }
  function step(direction,ended=false){
    if(!tracks.length)return;
    if(current<0){setTrack(0,true);return;}
    if(ended&&repeat===2){audio.currentTime=0;playAudio();return;}
    let idx=playingOrder.indexOf(current)+direction;
    if(idx>=playingOrder.length){if(ended&&repeat===0){audio.pause();audio.currentTime=0;return;}idx=0;}
    if(idx<0)idx=playingOrder.length-1;
    setTrack(playingOrder[idx],true);
  }
  ui.play.addEventListener('click',toggle);
  $('prev').addEventListener('click',()=>{if(audio.currentTime>3)audio.currentTime=0;else step(-1);});
  $('next').addEventListener('click',()=>step(1));
  audio.addEventListener('play',()=>{
    document.body.classList.add('playing');
    ui.play.setAttribute('aria-label','Pause');
    if('mediaSession' in navigator)navigator.mediaSession.playbackState='playing';
  });
  audio.addEventListener('pause',()=>{
    document.body.classList.remove('playing');
    ui.play.setAttribute('aria-label','Play');
    if('mediaSession' in navigator)navigator.mediaSession.playbackState='paused';
  });
  audio.addEventListener('ended',()=>step(1,true));
  audio.addEventListener('loadedmetadata',()=>ui.duration.textContent=fmt(audio.duration));
  audio.addEventListener('loadstart',()=>showSongLoad('Loading song'));
  audio.addEventListener('waiting',()=>showSongLoad('Buffering'));
  audio.addEventListener('stalled',()=>showSongLoad('Buffering'));
  audio.addEventListener('progress',()=>{
    if(busy.kind==='upload'||busy.kind==='library')return;
    const ratio=bufferRatio();
    if(ratio!=null&&ratio>=0.995)clearBusy('song');
    else if(audio.readyState<3||audio.networkState===audio.NETWORK_LOADING)showSongLoad(audio.readyState<2?'Loading song':'Buffering');
  });
  audio.addEventListener('canplaythrough',()=>clearBusy('song'));
  audio.addEventListener('playing',()=>{
    const ratio=bufferRatio();
    if(ratio==null||ratio>=0.995||audio.readyState>=4)clearBusy('song');
  });
  audio.addEventListener('timeupdate',()=>{if(!seeking&&audio.duration>0&&Number.isFinite(audio.duration)){ui.seek.value=Math.round(audio.currentTime/audio.duration*1000);paint(ui.seek);}ui.elapsed.textContent=fmt(audio.currentTime);ui.duration.textContent=fmt(audio.duration);if('mediaSession' in navigator&&navigator.mediaSession.setPositionState&&Number.isFinite(audio.duration)&&audio.duration>0){try{navigator.mediaSession.setPositionState({duration:audio.duration,position:audio.currentTime,playbackRate:audio.playbackRate});}catch{}}});
  audio.addEventListener('error',()=>{clearBusy('song');if(audio.src)toast('This audio format could not be played');});
  ui.seek.addEventListener('input',()=>{seeking=true;paint(ui.seek);if(audio.duration>0)ui.elapsed.textContent=fmt(+ui.seek.value/1000*audio.duration);});
  ui.seek.addEventListener('change',()=>{if(audio.duration>0)audio.currentTime=+ui.seek.value/1000*audio.duration;seeking=false;});
  ui.volume.value=settings.read('volume',70);audio.volume=+ui.volume.value/100;paint(ui.volume);
  ui.volumeLabel=$('volumeLabel');ui.volumeLabel.textContent=ui.volume.value+'%';
  ui.volume.addEventListener('input',()=>{audio.volume=+ui.volume.value/100;audio.muted=false;settings.write('volume',+ui.volume.value);ui.volumeLabel.textContent=ui.volume.value+'%';paint(ui.volume);syncMute();});
  ui.mute.addEventListener('click',()=>{audio.muted=!audio.muted;syncMute();});
  function syncMute(){const muted=audio.muted||audio.volume===0;ui.volumeIcon.hidden=muted;ui.mutedIcon.hidden=!muted;ui.mute.setAttribute('aria-label',muted?'Unmute':'Mute');}
  function renderList(){
    const q=ui.search.value.toLowerCase().trim();ui.songs.textContent='';
    let visible=0;
    tracks.forEach((t,i)=>{
      if(q&&!`${t.title} ${t.artist} ${t.albumArtist||''} ${t.album||''}`.toLowerCase().includes(q))return;
      visible++;
      const li=document.createElement('li'); li.className='song-row';
      const b=document.createElement('button');b.className='song-button'+(i===current?' active':'');b.type='button';
      const art=document.createElement('span');art.className='mini-art';
      const cover=getCover(t);
      if(cover){const img=document.createElement('img');img.src=cover;img.alt='';img.onerror=()=>{img.remove();art.textContent='♫';};art.append(img);}else art.textContent='♫';
      const meta=document.createElement('span');meta.className='list-meta';const title=document.createElement('strong');title.textContent=t.title||'Untitled';const artist=document.createElement('small');artist.textContent=formatArtistLine(t);meta.append(title,artist);
      const arrow=document.createElement('span');arrow.className='song-arrow';arrow.textContent=i===current?'●':'▶';
      b.append(art,meta,arrow);b.addEventListener('click',()=>{setTrack(i,true);panel(null);});
      const del=document.createElement('button');del.className='song-remove';del.type='button';
      del.title='Remove song';del.setAttribute('aria-label','Remove '+(t.title||'song'));
      del.innerHTML='<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M3 6h18M8 6V4h8v2M6 6l1 14h10l1-14"/></svg>';
      del.addEventListener('click',e=>{e.stopPropagation();askRemoveTrack(t);});
      li.append(b,del);ui.songs.append(li);
    });
    ui.empty.hidden=visible>0;
    ui.empty.querySelector('strong').textContent=tracks.length&&q?'No matching songs':'No tracks here yet';
    ui.empty.querySelector('span').textContent=tracks.length&&q?'Try another search term.':'Add a music file to start listening.';
    ui.count.textContent=`${tracks.length} ${tracks.length===1?'song':'songs'}`;
    ui.libraryCount.textContent=tracks.length;
  }
  function cmpText(a, b, desc){
    const sa = (a || '').trim(), sb = (b || '').trim();
    if(!sa && !sb) return 0;
    if(!sa) return 1;
    if(!sb) return -1;
    const r = sa.localeCompare(sb, undefined, {sensitivity:'base', numeric:true});
    return desc ? -r : r;
  }
  function sortTracks(){
    const activeId = current >= 0 && tracks[current] ? tracks[current].id : null;
    tracks.sort((a, b) => {
      let r = 0;
      switch(sortMode){
        case 'name-desc':   r = cmpText(a.title, b.title, true); break;
        case 'date-desc':   r = (b.addedAt || 0) - (a.addedAt || 0); break;
        case 'date-asc':    r = (a.addedAt || 0) - (b.addedAt || 0); break;
        case 'artist-asc':  r = cmpText(a.artist || a.albumArtist, b.artist || b.albumArtist, false); break;
        case 'artist-desc': r = cmpText(a.artist || a.albumArtist, b.artist || b.albumArtist, true); break;
        case 'album-asc':   r = cmpText(a.album, b.album, false); break;
        case 'album-desc':  r = cmpText(a.album, b.album, true); break;
        default:            r = cmpText(a.title, b.title, false); break;
      }
      return r !== 0 ? r : cmpText(a.title, b.title, false);
    });
    if(activeId) current = tracks.findIndex(t => t.id === activeId);
    rebuildOrder();
  }
  if(ui.sort){
    ui.sort.value = sortMode;
    ui.sort.addEventListener('change', () => {
      sortMode = ui.sort.value;
      settings.write('sort', sortMode);
      sortTracks();
      renderList();
    });
  }
  ui.search.addEventListener('input',renderList);
  const localDb = {
    open(){
      return new Promise((res, rej) => {
        if(!window.indexedDB){ rej(); return; }
        const req = indexedDB.open('headset-apk-db', 1);
        req.onupgradeneeded = () => {
          const db = req.result;
          if(!db.objectStoreNames.contains('tracks')) db.createObjectStore('tracks', {keyPath:'id'});
        };
        req.onsuccess = () => res(req.result);
        req.onerror = () => rej(req.error);
      });
    },
    async getAll(){
      try{
        const db = await this.open();
        return await new Promise((res, rej) => {
          const tx = db.transaction('tracks', 'readonly');
          const r = tx.objectStore('tracks').getAll();
          r.onsuccess = () => res(r.result || []);
          r.onerror = () => rej(r.error);
        });
      }catch{ return []; }
    },
    async put(item){
      try{
        const db = await this.open();
        await new Promise((res, rej) => {
          const tx = db.transaction('tracks', 'readwrite');
          tx.objectStore('tracks').put(item);
          tx.oncomplete = () => res();
          tx.onerror = () => rej(tx.error);
        });
      }catch{}
    },
    async remove(id){
      try{
        const db = await this.open();
        await new Promise((res, rej) => {
          const tx = db.transaction('tracks', 'readwrite');
          tx.objectStore('tracks').delete(id);
          tx.oncomplete = () => res();
          tx.onerror = () => rej(tx.error);
        });
      }catch{}
    }
  };

  function confirmRemoveDialog(track){
    return new Promise(resolve => {
      const modal = $('confirmModal');
      const titleEl = $('confirmTitle');
      const bodyEl = $('confirmBody');
      const okBtn = $('confirmOk');
      const cancelBtn = $('confirmCancel');
      if(!modal || !okBtn || !cancelBtn){ resolve(window.confirm(`Remove "${track.title || 'this song'}"?`)); return; }
      titleEl.textContent = `Remove "${track.title || 'this song'}"?`;
      bodyEl.textContent = track.local
        ? 'This will remove the song from your HeadSet library.'
        : 'This will permanently delete the audio file from your music folder.';
      modal.hidden = false;
      cancelBtn.focus();
      const cleanup = result => {
        modal.hidden = true;
        okBtn.removeEventListener('click', onOk);
        cancelBtn.removeEventListener('click', onCancel);
        modal.removeEventListener('click', onBackdrop);
        document.removeEventListener('keydown', onKey);
        resolve(result);
      };
      const onOk = () => cleanup(true);
      const onCancel = () => cleanup(false);
      const onBackdrop = e => { if(e.target === modal) cleanup(false); };
      const onKey = e => { if(e.key === 'Escape'){ e.stopPropagation(); cleanup(false); } };
      okBtn.addEventListener('click', onOk);
      cancelBtn.addEventListener('click', onCancel);
      modal.addEventListener('click', onBackdrop);
      document.addEventListener('keydown', onKey);
    });
  }

  async function askRemoveTrack(track){
    if(!track) return;
    const confirmed = await confirmRemoveDialog(track);
    if(!confirmed) return;

    if(!isStandalone && !track.local){
      try{
        const res = await fetch('/api/delete?id=' + encodeURIComponent(track.id), {method:'POST'});
        if(!res.ok) throw Error('Delete failed');
      }catch{
        toast('Could not remove song from server');
        return;
      }
    } else if(isStandalone){
      await localDb.remove(track.id);
    }

    const wasCurrent = current >= 0 && tracks[current] && tracks[current].id === track.id;
    const wasPlaying = wasCurrent && !audio.paused;
    const idx = tracks.findIndex(t => t.id === track.id);
    if(idx >= 0) tracks.splice(idx, 1);

    if(wasCurrent){
      audio.pause();
      if(tracks.length){
        const nextIdx = Math.min(idx, tracks.length - 1);
        setTrack(nextIdx, wasPlaying);
      } else {
        current = -1;
        audio.removeAttribute('src');
        audio.load();
        ui.title.textContent = 'Your music, your space.';
        ui.artist.textContent = 'Pick a song to begin';
        ui.label.textContent = 'READY TO PLAY';
        ui.cover.hidden = true;
        ui.fallback.hidden = false;
        ui.seek.value = 0; paint(ui.seek);
        ui.elapsed.textContent = '0:00'; ui.duration.textContent = '0:00';
      }
    } else if(current > idx && idx >= 0){
      current--;
    }

    rebuildOrder();
    renderList();
    toast(`Removed: ${track.title || 'song'}`);
  }

  function parseId3FromBuffer(buf){
    const u = new Uint8Array(buf);
    if(u.length < 10 || u[0] !== 73 || u[1] !== 68 || u[2] !== 51) return {};
    const ver = u[3], flags = u[5];
    const tagSize = ((u[6]&0x7f)<<21)|((u[7]&0x7f)<<14)|((u[8]&0x7f)<<7)|(u[9]&0x7f);
    let pos = 10;
    const end = Math.min(u.length, 10 + tagSize);
    if((flags & 0x40) && pos + 4 <= end){
      const ext = ver === 4 ? (((u[pos]&0x7f)<<21)|((u[pos+1]&0x7f)<<14)|((u[pos+2]&0x7f)<<7)|(u[pos+3]&0x7f)) : (((u[pos]<<24)|(u[pos+1]<<16)|(u[pos+2]<<8)|u[pos+3])>>>0) + 4;
      pos += ext;
    }
    const dec = (bytes, enc) => {
      try{
        const label = enc === 1 || enc === 2 ? 'utf-16' : enc === 3 ? 'utf-8' : 'iso-8859-1';
        return new TextDecoder(label).decode(bytes).replace(/\0.*$/,'').trim();
      }catch{ return ''; }
    };
    const out = {};
    while(pos < end){
      const hLen = ver === 2 ? 6 : 10;
      if(pos + hLen > end || u[pos] === 0) break;
      const id = String.fromCharCode(...u.slice(pos, pos + (ver === 2 ? 3 : 4)));
      const sz = ver === 2 ? ((u[pos+3]<<16)|(u[pos+4]<<8)|u[pos+5])
               : ver === 4 ? (((u[pos+4]&0x7f)<<21)|((u[pos+5]&0x7f)<<14)|((u[pos+6]&0x7f)<<7)|(u[pos+7]&0x7f))
               : (((u[pos+4]<<24)|(u[pos+5]<<16)|(u[pos+6]<<8)|u[pos+7])>>>0);
      if(sz <= 0 || pos + hLen + sz > end) break;
      const d = u.slice(pos + hLen, pos + hLen + sz);
      if(id === 'TIT2' || id === 'TT2') out.title = dec(d.slice(1), d[0]);
      else if(id === 'TPE1' || id === 'TP1') out.artist = dec(d.slice(1), d[0]);
      else if(id === 'TPE2' || id === 'TP2') out.albumArtist = dec(d.slice(1), d[0]);
      else if(id === 'TALB' || id === 'TAL') out.album = dec(d.slice(1), d[0]);
      else if((id === 'APIC' || id === 'PIC') && !out.coverBlob && d.length > 8){
        const enc = d[0];
        let p = 1;
        if(id === 'PIC'){ p += 3; } else { while(p < d.length && d[p] !== 0) p++; p++; }
        p++; // picture type
        if(enc === 1 || enc === 2){ while(p + 1 < d.length && !(d[p] === 0 && d[p+1] === 0)) p += 2; p += 2; }
        else { while(p < d.length && d[p] !== 0) p++; p++; }
        if(p < d.length){
          const img = d.slice(p);
          const mime = (img[0]===0x89 && img[1]===0x50) ? 'image/png' : 'image/jpeg';
          out.coverBlob = new Blob([img], {type: mime});
        }
      }
      pos += hLen + sz;
    }
    return out;
  }

  async function enrichLocalFile(file){
    const base = file.name.replace(/\.[^.]+$/, '');
    const split = base.indexOf(' - ');
    const tilde = base.indexOf(' ~ ');
    let fileArtist = '', fileTitle = base;
    if(split > 0){ fileArtist = base.slice(0, split).trim(); fileTitle = base.slice(split + 3).trim(); }
    else if(tilde > 0){ fileArtist = base.slice(0, tilde).trim(); fileTitle = base.slice(tilde + 3).trim(); }

    let tags = {};
    try{
      const slice = await file.slice(0, Math.min(file.size, 2 * 1024 * 1024)).arrayBuffer();
      tags = parseId3FromBuffer(slice);
    }catch{}

    let title = tags.title || fileTitle;
    let artist = tags.artist || fileArtist;
    let albumArtist = tags.albumArtist || artist;
    let album = tags.album || '';
    let coverBlob = tags.coverBlob || null;
    let coverUrl = coverBlob ? URL.createObjectURL(coverBlob) : null;

    if(!coverUrl || !album || !albumArtist){
      try{
        const q = (artist ? `${artist} ${title}` : base)
          .replace(/\[[^\]]*\]/g, ' ')
          .replace(/\((official\s*(audio|video|music\s*video|lyric\s*video|visualizer)|lyrics?|audio|hd|4k|hq)\)/gi, ' ')
          .replace(/\b(ft\.?|feat\.?)\s+/gi, ' ')
          .replace(/[_~]/g, ' ').replace(/\s+/g, ' ').trim();
        const ctrl = new AbortController();
        const timer = setTimeout(() => ctrl.abort(), 4000);
        const res = await fetch(`https://itunes.apple.com/search?term=${encodeURIComponent(q)}&media=music&entity=song&limit=1`, {signal: ctrl.signal});
        clearTimeout(timer);
        if(res.ok){
          const json = await res.json();
          const hit = json.results && json.results[0];
          if(hit){
            if(!tags.title && hit.trackName) title = hit.trackName;
            if(!artist && hit.artistName) artist = hit.artistName;
            if(!albumArtist) albumArtist = hit.collectionArtistName || hit.artistName || artist;
            if(!album && hit.collectionName) album = hit.collectionName;
            if(!coverUrl && hit.artworkUrl100){
              const hiRes = hit.artworkUrl100.replace(/\d+x\d+bb/, '600x600bb');
              try{
                const imgRes = await fetch(hiRes);
                if(imgRes.ok){
                  coverBlob = await imgRes.blob();
                  coverUrl = URL.createObjectURL(coverBlob);
                }
              }catch{ coverUrl = hiRes; }
            }
          }
        }
      }catch{}
    }
    if(coverUrl && coverUrl.startsWith('blob:')) currentObjectUrls.push(coverUrl);
    return { title, artist, albumArtist, album, coverBlob, coverUrl };
  }

  async function loadTracks(targetId = null, notify = false){
    const showLibraryLoad = busy.kind !== 'upload' && busy.kind !== 'song';
    if(showLibraryLoad) setBusy('library', 'Loading library', null);
    try{
      let remote = [];
      if(!isStandalone){
        const res = await fetch('/api/tracks', {cache: 'no-store'});
        if(!res.ok) throw Error('Server unavailable');
        remote = await res.json();
      } else {
        const stored = await localDb.getAll();
        const existingIds = new Set(tracks.map(t => t.id));
        for(const item of stored){
          if(existingIds.has(item.id) || !item.file) continue;
          const src = URL.createObjectURL(item.file);
          currentObjectUrls.push(src);
          const coverUrl = item.coverBlob ? URL.createObjectURL(item.coverBlob) : (item.coverUrl || null);
          if(coverUrl && coverUrl.startsWith('blob:')) currentObjectUrls.push(coverUrl);
          tracks.push({
            id: item.id, title: item.title, artist: item.artist,
            albumArtist: item.albumArtist || '', album: item.album || '',
            local: true, src, cover: !!coverUrl, coverUrl,
            addedAt: item.addedAt || 0
          });
        }
      }
      const local = tracks.filter(t => t.local);
      tracks = [...remote, ...local];
      sortTracks();

      if (targetId) {
        const idx = tracks.findIndex(t => t.id === targetId);
        if (idx >= 0) {
          setTrack(idx, true);
        } else if (tracks.length) {
          setTrack(tracks.length - 1, true);
        }
      } else if (current >= 0 && !audio.paused) {
        const keep = tracks[current]?.id;
        const idx = tracks.findIndex(t => t.id === keep);
        if (idx >= 0) {
          current = idx;
          syncTrackDisplay(tracks[idx]);
        }
      } else {
        const keep = tracks[current]?.id ?? settings.read('last', null);
        const idx = tracks.findIndex(t => t.id === keep);
        if (idx >= 0) setTrack(idx, false);
        else if (tracks.length) setTrack(0, false);
        else {
          current = -1;
          ui.title.textContent = 'Your music, your space.';
          ui.artist.textContent = 'Pick a song to begin';
        }
      }
      rebuildOrder();
      renderList();
      if(!autoRefreshDone && tracks.some(t => !t.local && (!t.cover || !t.album))){
        autoRefreshDone = true;
        setTimeout(() => loadTracks(), 3000);
      }
      if(notify) toast('Library refreshed');
    }catch(err){
      renderList();
      if(notify) toast('Server not available');
    }finally{
      clearBusy('library');
    }
  }

  function uploadFile(file, onProgress){
    return new Promise(resolve => {
      const xhr = new XMLHttpRequest();
      xhr.open('POST', '/api/upload');
      xhr.setRequestHeader('X-Filename', encodeURIComponent(file.name));
      xhr.upload.onprogress = e => { if(e.lengthComputable) onProgress(e.loaded, e.total); };
      xhr.onload = () => {
        try { resolve(xhr.status >= 200 && xhr.status < 300 ? JSON.parse(xhr.responseText) : null); }
        catch { resolve(null); }
      };
      xhr.onerror = () => resolve(null);
      xhr.send(file);
    });
  }
  async function handleFiles(fileList){
    const files = Array.from(fileList || []).filter(file => /\.(mp3|m4a|aac|wav|ogg|oga|opus|flac|webm)$/i.test(file.name));
    if(!files.length){ toast('No supported audio files selected'); return; }
    let lastUploadedId = null;
    let count = 0;
    const totalBytes = files.reduce((sum, file) => sum + (file.size || 0), 0) || 1;
    let finishedBytes = 0;
    setBusy('upload', 'Adding music', 0);

    for(const file of files){
      let uploaded = false;
      if(!isStandalone){
        try {
          const data = await uploadFile(file, loaded => {
            setBusy('upload', 'Adding music', (finishedBytes + loaded) / totalBytes);
          });
          if(data && data.ok){
            uploaded = true;
            lastUploadedId = data.id;
            count++;
          }
        }catch(e){
          console.warn('Upload error, using local blob:', e);
        }
      }
      finishedBytes += file.size || 0;

      if(!uploaded){
        try {
          const url = URL.createObjectURL(file);
          currentObjectUrls.push(url);
          const meta = await enrichLocalFile(file);
          const id = 'local:' + Date.now() + '_' + Math.random().toString(36).slice(2);
          const addedAt = Date.now();
          const localTrack = {
            id,
            title: meta.title,
            artist: meta.artist,
            albumArtist: meta.albumArtist,
            album: meta.album,
            local: true,
            src: url,
            cover: !!meta.coverUrl,
            coverUrl: meta.coverUrl,
            addedAt
          };
          tracks.push(localTrack);
          if(isStandalone){
            await localDb.put({
              id, title: meta.title, artist: meta.artist,
              albumArtist: meta.albumArtist, album: meta.album,
              coverBlob: meta.coverBlob || null,
              coverUrl: (!meta.coverBlob && meta.coverUrl) ? meta.coverUrl : null,
              addedAt,
              file
            });
          }
          lastUploadedId = localTrack.id;
          count++;
        }catch(err){}
      }
    }

    if(ui.fileInput) ui.fileInput.value = '';
    clearBusy('upload');

    if(count > 0){
      await loadTracks(lastUploadedId);
      rebuildOrder();
      renderList();
      const currentTrack = tracks[current];
      toast(`Added: ${currentTrack ? currentTrack.title : count + ' song(s)'}`);
    } else {
      toast('No supported audio files selected');
    }
  }

  ui.fileInput.addEventListener('change', () => handleFiles(ui.fileInput.files));

  window.addEventListener('dragover', e => { e.preventDefault(); e.stopPropagation(); });
  window.addEventListener('drop', e => {
    e.preventDefault();
    e.stopPropagation();
    if(e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files.length){
      handleFiles(e.dataTransfer.files);
    }
  });
  function initAudioContext(){
    if(audioContext)return;
    try{
      audioContext=new (window.AudioContext||window.webkitAudioContext)();
      const src=audioContext.createMediaElementSource(audio);
      filters=frequencies.map((f,i)=>{const filter=audioContext.createBiquadFilter();filter.type=i===0?'lowshelf':i===4?'highshelf':'peaking';filter.frequency.value=f;filter.Q.value=1;filter.gain.value=gains[i];return filter;});
      let prev=src;filters.forEach(f=>{prev.connect(f);prev=f;});prev.connect(audioContext.destination);
    }catch(e){console.warn('Equalizer not supported',e);audioContext=null;}
  }
  function renderGains(){gains.forEach((g,i)=>{$('eq'+i).value=g;$('db'+i).textContent=(g>0?'+':'')+g;});}
  renderGains();
  function applyGains(values){gains=[...values];gains.forEach((g,i)=>{if(filters[i])filters[i].gain.value=g;});settings.write('gains',gains);renderGains();}
  document.querySelectorAll('.preset').forEach(btn=>btn.addEventListener('click',()=>{const preset=btn.dataset.preset;initAudioContext();applyGains(presets[preset]);settings.write('preset',preset);document.querySelectorAll('.preset').forEach(b=>b.classList.toggle('selected',b===btn));}));
  document.querySelectorAll('.eq-band input').forEach((input,i)=>input.addEventListener('input',()=>{initAudioContext();gains[i]=+input.value;applyGains(gains);document.querySelectorAll('.preset').forEach(b=>b.classList.remove('selected'));settings.write('preset','custom');}));
  document.querySelectorAll('.preset').forEach(b=>b.classList.toggle('selected',b.dataset.preset===settings.read('preset','flat')));
  ui.speed.value=settings.read('speed',1);audio.playbackRate=+ui.speed.value;ui.speedLabel.textContent=(+ui.speed.value).toFixed(2)+'×';paint(ui.speed);
  ui.speed.addEventListener('input',()=>{audio.playbackRate=+ui.speed.value;ui.speedLabel.textContent=(+ui.speed.value).toFixed(2)+'×';paint(ui.speed);settings.write('speed',+ui.speed.value);});
  if('mediaSession' in navigator){
    const handlers={play:playAudio,pause:()=>audio.pause(),previoustrack:()=>step(-1),nexttrack:()=>step(1),seekbackward:()=>audio.currentTime=Math.max(0,audio.currentTime-10),seekforward:()=>audio.currentTime=Math.min(audio.duration||0,audio.currentTime+10),seekto:({seekTime})=>audio.currentTime=seekTime};
    for(const [name,handler] of Object.entries(handlers)){try{navigator.mediaSession.setActionHandler(name,handler);}catch{}}
  }
  document.addEventListener('keydown',event=>{
    if(event.key==='Escape'){panel(null);return;}
    if(event.ctrlKey||event.metaKey||event.altKey||event.target.closest('input,button,textarea'))return;
    switch(event.key.toLowerCase()){
      case ' ':event.preventDefault();toggle();break;
      case 'arrowleft':audio.currentTime=Math.max(0,audio.currentTime-5);break;
      case 'arrowright':audio.currentTime=Math.min(audio.duration||0,audio.currentTime+5);break;
      case 'n':step(1);break;case 'p':step(-1);break;
      case 's':ui.shuffle.click();break;case 'r':ui.repeat.click();break;
      case 'm':ui.mute.click();break;case 'l':panel('library');break;case 'e':panel('settings');break;
    }
  });
  window.addEventListener('beforeunload',()=>currentObjectUrls.forEach(u=>URL.revokeObjectURL(u)));
  paint(ui.seek);updateModes();syncMute();loadTracks();
})();
