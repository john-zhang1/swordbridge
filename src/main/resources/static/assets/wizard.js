// Progressive enhancement only: every page works without this file.
// Session time-out warning (WCAG 2.2.1): shown 2 minutes before the server session expires,
// with a one-click "Stay signed in". Work is saved at every step whatever happens.
(function () {
  'use strict';
  var body = document.body;
  var timeout = parseInt(body.getAttribute('data-session-timeout-seconds') || '0', 10);
  var warning = document.getElementById('timeout-warning');
  var stay = document.getElementById('stay-signed-in');
  if (!timeout || !warning || !stay || timeout <= 180) {
    return;
  }
  var warnAfterMs = (timeout - 120) * 1000;
  var timer = null;
  var returnFocus = null;

  function schedule() {
    clearTimeout(timer);
    timer = setTimeout(show, warnAfterMs);
  }
  function show() {
    returnFocus = document.activeElement;
    warning.hidden = false;      // role="alert" announces it
    stay.focus();
  }
  function hide() {
    warning.hidden = true;
    if (returnFocus && document.contains(returnFocus)) {
      returnFocus.focus();
    }
  }
  stay.addEventListener('click', function () {
    var token = document.querySelector('meta[name="_csrf"]');
    var header = document.querySelector('meta[name="_csrf_header"]');
    var headers = {};
    if (token && header) {
      headers[header.getAttribute('content')] = token.getAttribute('content');
    }
    fetch('/deposit/keepalive', { method: 'POST', headers: headers, credentials: 'same-origin' })
      .then(function () { hide(); schedule(); })
      .catch(function () { hide(); schedule(); });
  });
  document.addEventListener('keydown', function (e) {
    if (e.key === 'Escape' && !warning.hidden) {
      hide();
    }
  });
  schedule();
}());
