'use strict';

function campusMapPaths(data) {
  const rows = data.trim().split(/\r?\n/).filter(line => line && !line.startsWith('#')).map(line => {
    const [layer, , code, coordinates] = line.split('\t');
    const rings = coordinates.split('|').map(ring => ring.trim().split(/\s+/).map(pair => pair.split(',').map(Number)));
    return {layer, code, rings};
  });
  const outline = rows.find(row => row.layer === 'CAMPUS').rings[0];
  const latitudes = outline.map(point => point[0]), longitudes = outline.map(point => point[1]);
  const north = Math.max(...latitudes), south = Math.min(...latitudes);
  const east = Math.max(...longitudes), west = Math.min(...longitudes);
  const latitude = (north + south) / 2, longitude = (east + west) / 2;
  const ratio = Math.cos(latitude * Math.PI / 180);
  const scale = Math.min(766 / ((east - west) * ratio), 562 / (north - south));
  const fragment = document.createDocumentFragment();
  for (const {layer, code, rings} of rows) {
    const path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
    const line = layer === 'ROAD' || layer === 'STREET';
    const shapes = rings.map(ring => 'M' + ring.map(([lat, lon]) => {
      const x = 425 + (lon - longitude) * ratio * scale, y = 325 - (lat - latitude) * scale;
      return x.toFixed(2) + ' ' + y.toFixed(2);
    }).join('L') + (line ? '' : 'Z'));
    path.setAttribute('d', shapes.join(''));
    path.setAttribute('class', 'map-' + layer.toLowerCase());
    if (layer === 'BUILDING') path.dataset.code = code;
    fragment.append(path);
  }
  return fragment;
}

function setupCampusMap(panel, buildings) {
  const campus = panel.querySelector('#map-campus'), select = panel.querySelector('[name=building]');
  const svg = panel.querySelector('svg'), status = panel.querySelector('[role=status]');
  let loaded = '', generation = 0;
  function populate() {
    select.replaceChildren(new Option('暂不填写', ''));
    for (const [code, building] of Object.entries(buildings)) {
      if (building.campus === campus.value) select.add(new Option(building.label + '（' + code + '）', code));
    }
  }
  function highlight() {
    for (const shape of svg.querySelectorAll('[data-code]')) {
      shape.classList.toggle('selected', shape.dataset.code === select.value);
    }
  }
  async function draw() {
    const area = campus.value, request = ++generation;
    loaded = '';
    svg.replaceChildren();
    status.textContent = '正在加载校区地图…';
    try {
      const response = await fetch('/campus-map/' + area.toLowerCase() + '.tsv');
      if (!response.ok) throw new Error();
      const data = await response.text();
      if (request !== generation || !panel.isConnected) return;
      svg.replaceChildren(campusMapPaths(data));
      loaded = area;
      status.textContent = '可点选绿色楼栋，或从列表选择。';
      highlight();
    } catch {
      if (request === generation) status.textContent = '地图加载失败，仍可从列表选择楼栋。';
    }
  }
  svg.addEventListener('click', event => {
    const code = event.target.dataset.code;
    if (code && buildings[code]?.campus === campus.value) {
      select.value = code;
      highlight();
    }
  });
  select.addEventListener('change', highlight);
  campus.addEventListener('change', () => { populate(); draw(); });
  panel.addEventListener('toggle', () => { if (panel.open && loaded !== campus.value) draw(); });
  populate();
}
