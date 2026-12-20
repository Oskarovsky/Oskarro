import {ChangeDetectorRef, Component, OnInit} from '@angular/core';
import {firstValueFrom} from 'rxjs';
import {AdminService, UploadSettings, UploadView} from './admin.service';
import {RefreshAfterHttpDirective} from '../services/ui-refresh';
import {TrackService} from '../services/track/track.service';
import {GENRES} from '../tracks/genres';

interface Row {
  file: File;
  artist: string;
  title: string;
  version: string;
  genre: string;
  similar: Array<{track: any, sameFile: boolean}>;
  state: 'ready' | 'sending' | 'waiting' | 'done' | 'failed';
  progress: number;
  message: string;
  trackId?: number;
  uploadId?: string;
  cover?: string;
}

/** Splits "Artist - Title (Version).mp3" into fields the admin can still correct. */
export function fieldsFromFileName(name: string) {
  let base = name.replace(/\.mp3$/i, '').replace(/_/g, ' ').replace(/\s+/g, ' ').trim();
  let version = '';
  const bracket = base.match(/^(.*?)[\s]*[(\[]([^()\[\]]+)[)\]]\s*$/);
  if (bracket) {
    base = bracket[1].trim();
    version = bracket[2].trim();
  }
  const dash = base.search(/\s[-–—]\s/);
  if (dash < 0) {
    return {artist: '', title: base, version};
  }
  return {artist: base.slice(0, dash).trim(), title: base.slice(dash + 3).trim(), version};
}

@Component({
  selector: 'app-admin-upload',
  standalone: false,
  hostDirectives: [RefreshAfterHttpDirective],
  template: `
    <header class="adm-head">
      <div>
        <p class="kicker">Panel administratora</p>
        <h1>Wgraj mp3</h1>
      </div>
      <span class="adm-muted" *ngIf="settings?.configured">Konto soundfiles.eu: <strong>{{ settings.account }}</strong></span>
    </header>

    <p class="adm-error" *ngIf="settings && !settings.configured" role="alert">
      Serwer nie ma jeszcze konta soundfiles.eu. Wgraj login i hasło skryptem <code>soundfiles-konto.sh</code> z sejfu.
    </p>
    <p class="adm-error" *ngIf="error" role="alert">{{ error }}</p>

    <label class="upl-drop" [class.over]="dragOver"
           (dragover)="$event.preventDefault(); dragOver = true" (dragleave)="dragOver = false" (drop)="dropped($event)">
      <input type="file" accept=".mp3,audio/mpeg" multiple (change)="picked($event)" hidden>
      <strong>Wybierz pliki mp3</strong> albo przeciągnij je tutaj
      <span class="adm-muted">Nazwy uzupełnię z nazw plików („Wykonawca - Tytuł (Wersja).mp3") — popraw je przed wysłaniem.</span>
    </label>

    <div class="adm-toolbar" *ngIf="rows.length">
      <label>Gatunek dla wszystkich
        <select class="adm-input" [(ngModel)]="genreForAll" (change)="applyGenre()">
          <option value="">—</option>
          <option *ngFor="let g of genres" [value]="g.id">{{ g.label }}</option>
        </select>
      </label>
      <button class="adm-btn primary" type="button" (click)="sendAll()" [disabled]="busy || !ready.length || !settings?.configured">
        {{ busy ? 'Wysyłam…' : 'Wyślij (' + ready.length + ')' }}
      </button>
      <button class="adm-btn" type="button" (click)="clearDone()" [disabled]="busy">Wyczyść gotowe</button>
    </div>

    <div class="adm-table-wrap" *ngIf="rows.length">
      <table class="adm-table upl-table">
        <thead><tr><th>Plik</th><th>Wykonawca</th><th>Tytuł</th><th>Wersja</th><th>Gatunek</th><th>Stan</th><th></th></tr></thead>
        <tbody>
          <tr *ngFor="let row of rows">
            <td><strong class="upl-file">{{ row.file.name }}</strong><br><span class="adm-muted">{{ size(row.file.size) }}</span></td>
            <td><input class="adm-input" [(ngModel)]="row.artist" [disabled]="locked(row)" (change)="checkSimilar(row)" aria-label="Wykonawca"></td>
            <td><input class="adm-input" [(ngModel)]="row.title" [disabled]="locked(row)" (change)="checkSimilar(row)" aria-label="Tytuł"></td>
            <td><input class="adm-input" [(ngModel)]="row.version" [disabled]="locked(row)" placeholder="np. Extended" aria-label="Wersja"></td>
            <td>
              <select class="adm-input" [(ngModel)]="row.genre" [disabled]="locked(row)" aria-label="Gatunek">
                <option value="">wybierz…</option>
                <option *ngFor="let g of genres" [value]="g.id">{{ g.label }}</option>
              </select>
            </td>
            <td class="upl-state">
              <ng-container [ngSwitch]="row.state">
                <span *ngSwitchCase="'ready'" class="adm-muted">gotowy</span>
                <span *ngSwitchCase="'sending'">wysyłam na serwer… {{ row.progress }}%
                  <span class="upl-bar"><span [style.width.%]="row.progress"></span></span></span>
                <span *ngSwitchCase="'waiting'">wrzucam na soundfiles…</span>
                <span *ngSwitchCase="'done'" class="upl-done">
                  <img [src]="coverOf(row)" alt="" width="44" height="44">
                  <span><span class="adm-pill ok"><a [routerLink]="['/track', row.trackId]" target="_blank">dodany ↗</a></span>
                    <span class="adm-muted upl-cover-note">{{ coverNote(row.cover) }}</span></span>
                </span>
                <span *ngSwitchCase="'failed'" class="adm-pill bad" [title]="row.message">błąd</span>
              </ng-container>
              <div class="upl-note bad" *ngIf="row.state === 'failed'">{{ row.message }}</div>
              <div class="upl-note warn" *ngIf="row.similar.length && row.state !== 'done'">
                Podobny już jest:
                <a *ngFor="let s of row.similar.slice(0, 2)" [routerLink]="['/track', s.track.id]" target="_blank">
                  {{ s.track.artist }} – {{ s.track.title }}{{ s.sameFile ? ' (ten sam plik)' : '' }}</a>
              </div>
            </td>
            <td><button class="adm-btn danger" type="button" (click)="remove(row)" [disabled]="locked(row)" title="Usuń z listy">✕</button></td>
          </tr>
        </tbody>
      </table>
    </div>
  `
})
export class AdminUploadComponent implements OnInit {
  readonly genres = GENRES;
  settings: UploadSettings | null = null;
  rows: Row[] = [];
  genreForAll = '';
  busy = false;
  dragOver = false;
  error = '';

  constructor(private admin: AdminService, private trackService: TrackService, private view: ChangeDetectorRef) {}

  coverOf(row: Row) {
    return this.trackService.coverUrl(row.trackId) + '?v=' + row.uploadId;
  }

  coverNote(source: string) {
    return source === 'DEEZER' || source === 'ITUNES' ? 'okładka z wydania' : source === 'GENERATED' ? 'okładka wygenerowana' : 'bez okładki';
  }

  /** Status changes land after the HTTP refresh has already run, so the view is redrawn here. */
  private show() {
    this.view.detectChanges();
  }

  ngOnInit() {
    this.admin.uploadSettings().subscribe({
      next: settings => this.settings = settings,
      error: () => this.error = 'Nie udało się sprawdzić ustawień wysyłania.'
    });
  }

  get ready() {
    return this.rows.filter(row => row.state === 'ready' || row.state === 'failed');
  }

  locked(row: Row) {
    return row.state === 'sending' || row.state === 'waiting' || row.state === 'done';
  }

  size(bytes: number) {
    return (bytes / 1024 / 1024).toFixed(1) + ' MB';
  }

  picked(event: Event) {
    const input = event.target as HTMLInputElement;
    this.add(Array.from(input.files || []));
    input.value = '';
  }

  dropped(event: DragEvent) {
    event.preventDefault();
    this.dragOver = false;
    this.add(Array.from(event.dataTransfer?.files || []));
  }

  add(files: File[]) {
    this.error = '';
    const skipped = files.filter(file => !/\.mp3$/i.test(file.name));
    for (const file of files.filter(f => /\.mp3$/i.test(f.name))) {
      if (this.rows.some(row => row.file.name === file.name && row.file.size === file.size)) {
        continue;
      }
      const row: Row = {file, ...fieldsFromFileName(file.name), genre: this.genreForAll, similar: [], state: 'ready', progress: 0, message: ''};
      this.rows.push(row);
      this.checkSimilar(row);
    }
    if (skipped.length) {
      this.error = 'Pominięto pliki inne niż mp3: ' + skipped.map(f => f.name).join(', ');
    }
  }

  applyGenre() {
    this.rows.filter(row => !this.locked(row)).forEach(row => row.genre = this.genreForAll);
  }

  checkSimilar(row: Row) {
    if (row.title.trim().length < 3 && row.artist.trim().length < 3) {
      row.similar = [];
      return;
    }
    this.trackService.similar({artist: row.artist.trim(), title: row.title.trim()})
      .subscribe({next: (list: any) => row.similar = list || [], error: () => row.similar = []});
  }

  remove(row: Row) {
    this.rows = this.rows.filter(item => item !== row);
  }

  clearDone() {
    this.rows = this.rows.filter(row => row.state !== 'done');
  }

  async sendAll() {
    const missing = this.ready.filter(row => !row.artist.trim() || !row.title.trim() || !row.genre);
    if (missing.length) {
      this.error = 'Uzupełnij wykonawcę, tytuł i gatunek: ' + missing.map(row => row.file.name).join(', ');
      return;
    }
    this.error = '';
    this.busy = true;
    for (const row of this.ready) {
      await this.send(row);
    }
    this.busy = false;
    this.show();
  }

  /** One file: pieces to our server, then the server puts it on soundfiles.eu and adds the track. */
  private async send(row: Row) {
    row.state = 'sending';
    row.progress = 0;
    row.message = '';
    this.show();
    try {
      if (!row.uploadId) {
        const started = await firstValueFrom(this.admin.startUpload(row.file.name, row.file.size));
        row.uploadId = started.id;
        const piece = this.settings.chunkSize;
        for (let offset = 0; offset < row.file.size; offset += piece) {
          await firstValueFrom(this.admin.uploadChunk(started.id, offset, row.file.slice(offset, offset + piece)));
          row.progress = Math.round(Math.min(row.file.size, offset + piece) / row.file.size * 100);
          this.show();
        }
      }
      row.state = 'waiting';
      this.show();
      let view = await firstValueFrom(this.admin.publishUpload(row.uploadId, {
        artist: row.artist.trim(), title: row.title.trim(), version: row.version.trim(), genre: row.genre
      }));
      while (view.status === 'QUEUED' || view.status === 'UPLOADING') {
        await new Promise(resolve => setTimeout(resolve, 1500));
        view = await firstValueFrom(this.admin.upload(row.uploadId));
      }
      this.finish(row, view);
    } catch (err: any) {
      row.state = 'failed';
      row.message = err?.error?.message || 'Nie udało się wysłać pliku.';
      if (err?.status === 404) {
        row.uploadId = undefined;
      }
      this.show();
    }
  }

  private finish(row: Row, view: UploadView) {
    if (view.status === 'DONE') {
      row.state = 'done';
      row.trackId = view.trackId;
      row.cover = view.cover;
      row.similar = [];
    } else {
      row.state = 'failed';
      row.message = view.error || 'soundfiles.eu nie przyjęło pliku.';
    }
    this.show();
  }
}
