import {Component, OnInit} from '@angular/core';
import {HttpClient} from '@angular/common/http';
import {environment} from '../../environments/environment';
import {RefreshAfterHttpDirective} from '../services/ui-refresh';
import {TokenStorageService} from '../services/auth/token-storage.service';

const DISMISSED = 'vixa-digest-invite-dismissed';

/**
 * Asks signed-in users once whether they want the Sunday mail with the week's new tracks.
 * The mail needs an explicit yes, so this only switches it on when they click.
 */
@Component({
  selector: 'app-digest-invite',
  standalone: false,
  hostDirectives: [RefreshAfterHttpDirective],
  template: `
    <div class="digest-invite" role="note" *ngIf="state !== 'hidden'">
      <ng-container *ngIf="state === 'ask'">
        <p class="join-title">{{ 'Nowości tygodnia co niedzielę' | t:'New this week, every Sunday' }}</p>
        <p class="meta">{{ 'W niedzielę wieczorem wyślemy Ci mail z numerami dodanymi w mijającym tygodniu — najpierw z Twoich ulubionych gatunków. Wyłączysz go jednym kliknięciem.' | t:'On Sunday evening we send you a mail with the tracks added that week — your favourite genres first. One click switches it off.' }}</p>
        <div class="join-actions">
          <button class="btn-accent" type="button" (click)="enable()" [disabled]="busy">{{ 'Tak, wysyłajcie' | t:'Yes, send it' }}</button>
          <button class="btn-ghost" type="button" (click)="dismiss()">{{ 'Nie, dziękuję' | t:'No, thanks' }}</button>
        </div>
      </ng-container>
      <p class="meta" *ngIf="state === 'done'">✓ {{ 'Gotowe — pierwszy mail przyjdzie w niedzielę wieczorem. Zmienisz to w profilu.' | t:'Done — the first mail arrives on Sunday evening. You can change it in your profile.' }}</p>
      <p class="meta" *ngIf="state === 'error'">{{ 'Nie udało się zapisać. Włączysz to też w profilu.' | t:'Could not save. You can also switch it on in your profile.' }}</p>
    </div>
  `
})
export class DigestInviteComponent implements OnInit {
  state: 'hidden' | 'ask' | 'done' | 'error' = 'hidden';
  busy = false;

  constructor(private http: HttpClient, private tokens: TokenStorageService) {}

  ngOnInit() {
    if (!this.tokens.getToken() || this.dismissed()) {
      return;
    }
    this.http.get<any>(environment.serverUrl + '/profile/me').subscribe({
      next: profile => this.state = profile?.email && profile.digestOptIn !== true ? 'ask' : 'hidden',
      error: () => this.state = 'hidden'
    });
  }

  enable() {
    this.busy = true;
    this.http.put<any>(environment.serverUrl + '/profile/me', {digestOptIn: true}).subscribe({
      next: () => {
        this.state = 'done';
        this.remember();
      },
      error: () => {
        this.busy = false;
        this.state = 'error';
      }
    });
  }

  dismiss() {
    this.state = 'hidden';
    this.remember();
  }

  private dismissed() {
    try {
      return localStorage.getItem(DISMISSED) === '1';
    } catch {
      return false;
    }
  }

  private remember() {
    try {
      localStorage.setItem(DISMISSED, '1');
    } catch {
      // Private mode: the question may come back next visit, which is fine.
    }
  }
}
