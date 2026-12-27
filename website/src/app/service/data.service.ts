import {Injectable} from "@angular/core";
import {ResourceWrapperDTO} from "../entity/generated/resourceWrapper";
import {HttpClient} from "@angular/common/http";
import {catchError, EMPTY, Observable} from "rxjs";

@Injectable({providedIn: "root"})
export class DataService {
	private resourceWrapperDTO?: ResourceWrapperDTO;
	private status: "loading" | "ok" | "error" = "loading";
	private errorMessage = "";
	private requestSequence = 0;
	private lastAppliedWrapperSequence = 0;

	constructor(private readonly httpClient: HttpClient) {
		this.sendGetRequest("operation/refresh");
	}

	public update(id?: string, skipResourceWrapperSync = false) {
		const tempResourceWrapperDTO = this.resourceWrapperDTO;
		if (this.resourceWrapperDTO) {
			const resourceWrapperDTOCopy: ResourceWrapperDTO = JSON.parse(JSON.stringify(this.resourceWrapperDTO));
			resourceWrapperDTOCopy.minecraftModelResources.length = 0;
			resourceWrapperDTOCopy.minecraftTextureResources.length = 0;
			this.sendPostRequest(`operation/update?${id ? `id=${encodeURIComponent(id)}` : ""}`, resourceWrapperDTOCopy, "text/plain", () => {
				if (skipResourceWrapperSync) {
					this.resourceWrapperDTO = tempResourceWrapperDTO;
				}
			}, !skipResourceWrapperSync);
		}
	}

	public create() {
		this.resourceWrapperDTO = new ResourceWrapperDTO();
	}

	public reset() {
		this.resourceWrapperDTO = undefined;
		this.sendGetRequest("upload/reset");
	}

	public preview(openDoors: boolean) {
		this.sendGetRequest(`operation/preview?doors=${openDoors ? "open" : "close"}`);
	}

	public reload() {
		this.sendGetRequest("operation/force-reload");
	}

	public resumeGame() {
		this.sendGetRequest("operation/resume-game");
	}

	public export(name: string, description: string) {
		this.sendGetRequest(`upload/export?name=${encodeURIComponent(name)}&description=${encodeURIComponent(description)}`);
	}

	public vehicles() {
		return this.resourceWrapperDTO?.vehicles ?? [];
	}

	public models() {
		return this.resourceWrapperDTO?.modelResources ?? [];
	}

	public textures() {
		return this.resourceWrapperDTO?.textureResources ?? [];
	}

	public minecraftModelResources() {
		return this.resourceWrapperDTO?.minecraftModelResources ?? [];
	}

	public minecraftTextureResources() {
		return this.resourceWrapperDTO?.minecraftTextureResources ?? [];
	}

	public getStatus() {
		return this.status;
	}

	public getErrorMessage() {
		return this.errorMessage;
	}

	public clearError() {
		this.errorMessage = "";
	}

	public hasData() {
		return !!this.resourceWrapperDTO;
	}

	public isMinecraftPaused() {
		return this.resourceWrapperDTO?.isMinecraftPaused ?? true;
	}

	public getExportDirectory() {
		return this.resourceWrapperDTO?.exportDirectory ?? "";
	}

	public sendGetRequest(endpoint: string, callback?: () => void, replaceWrapper = true, onError?: () => void) {
		this.sendRequest(this.httpClient.get<ResourceWrapperDTO>(DataService.getUrl(endpoint)), callback, replaceWrapper, onError);
	}

	public sendPostRequest(endpoint: string, body: any, contentType?: string, callback?: () => void, replaceWrapper = true, onError?: () => void) {
		this.sendRequest(this.httpClient.post<ResourceWrapperDTO>(DataService.getUrl(endpoint), body, contentType ? {headers: {"content-type": contentType}} : undefined), callback, replaceWrapper, onError);
	}

	private sendRequest(request: Observable<ResourceWrapperDTO>, callback?: () => void, replaceWrapper = true, onError?: () => void) {
		const sequence = ++this.requestSequence;
		request.pipe(catchError((error: any) => {
			const serverError = error?.error;
			const message = DataService.extractErrorMessage(error);
			this.errorMessage = message;
			// A failed action keeps the current editor state and shows the server's message;
			// only a failed initial load has no UI to keep.
			if (!this.resourceWrapperDTO) {
				this.status = "error";
			}
			if (onError) {
				onError();
			}
			return EMPTY;
		})).subscribe(data => {
			if (replaceWrapper && sequence < this.lastAppliedWrapperSequence) {
				return;
			}
			this.status = "ok";
			this.errorMessage = "";
			if (replaceWrapper) {
				this.lastAppliedWrapperSequence = sequence;
				this.resourceWrapperDTO = data;
			}
			if (callback) {
				callback();
			}
		});
	}

	public static getUrl(endpoint: string) {
		// The creator API is mounted at the webserver root (/mtr/api/creator/*), not
		// below /creator/. Resolving against document.baseURI put requests under
		// /creator/... (caught by the creator static servlet and answered with HTML),
		// so resolve against the origin explicitly instead.
		return `${document.location.origin}/mtr/api/creator/${endpoint}`;
	}

	private static extractErrorMessage(error: any): string {
		const serverError = error?.error;
		if (typeof serverError === "string" && serverError.trim()) {
			return serverError.trim();
		}
		if (serverError && typeof serverError === "object") {
			if (typeof serverError.error === "string" && serverError.error.trim()) {
				return serverError.error.trim();
			}
			if (typeof serverError.message === "string" && serverError.message.trim()) {
				return serverError.message.trim();
			}
		}
		const status = typeof error?.status === "number" ? ` (HTTP ${error.status})` : "";
		if (error?.statusText) {
			return `请求失败：${error.statusText}${status}`;
		}
		return `${error?.message ?? "请求失败"}${error?.message && status ? status : ""}`;
	}
}
