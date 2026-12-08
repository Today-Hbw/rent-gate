'use strict';

async function loadSiteFiling() {
  const containers = document.querySelectorAll('[data-site-filing]');
  if (!containers.length) return;

  try {
    const response = await fetch('/api/public/site-filing', {headers: {Accept: 'application/json'}});
    if (!response.ok) return;
    const filing = await response.json();
    for (const container of containers) {
      const links = [];
      if (typeof filing.icp === 'string' && filing.icp.trim()) {
        links.push([filing.icp, 'https://beian.miit.gov.cn/']);
      }
      if (typeof filing.public_security === 'string' && filing.public_security.trim()) {
        const code = filing.public_security.replace(/\D/g, '');
        links.push([filing.public_security, `https://beian.mps.gov.cn/#/query/webSearch?code=${encodeURIComponent(code)}`, '/assets/public-security-filing.png']);
      }
      container.replaceChildren(...links.map(([label, url, icon]) => {
        const link = document.createElement('a');
        if (icon) {
          const image = document.createElement('img');
          image.src = icon;
          image.alt = '';
          image.width = 20;
          image.height = 20;
          link.append(image);
        }
        link.append(document.createTextNode(label));
        link.href = url;
        link.target = '_blank';
        link.rel = 'noopener noreferrer';
        return link;
      }));
      container.hidden = links.length === 0;
    }
  } catch (_) {
    // A failed public-information request leaves the page's primary actions usable.
  }
}

loadSiteFiling();
